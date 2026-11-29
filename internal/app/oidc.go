package app

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"database/sql"
	"errors"
	"fmt"
	"html/template"
	"net/http"
	"slices"
	"sync"
	"time"

	"github.com/coreos/go-oidc/v3/oidc"
	"golang.org/x/oauth2"
)

const (
	oidcCallbackPath = "/auth/oidc/callback"
	oidcTxnTimeout   = 10 * time.Minute
	oidcMaxPending   = 1000
	oidcHTTPTimeout  = 10 * time.Second
)

// Asymmetric algorithms only: an HMAC-signed ID token would be keyed with the
// shared client secret.
var oidcSigningAlgs = []string{
	oidc.RS256, oidc.RS384, oidc.RS512, oidc.ES256, oidc.ES384, oidc.ES512,
	oidc.PS256, oidc.PS384, oidc.PS512, oidc.EdDSA,
}

var oidcErrorTemplate = template.Must(template.ParseFS(assets, "web/oidc-error.html"))

// errOIDCUnavailable marks failures to reach the provider, as opposed to
// responses that failed validation.
var errOIDCUnavailable = errors.New("OIDC provider unavailable")

type oidcErrorPage struct {
	Name, Error, Retry string
}

// oidcTxn is one authorization request, bound to the browser by a cookie.
// linkUser is set when a signed-in local account is linking an identity;
// linkInvite when someone is redeeming an administrator's link invite.
type oidcTxn struct {
	state, nonce, verifier string
	linkUser, linkInvite   string
	expires                time.Time
}

type oidcIdentity struct {
	subject, username string
	groups            []string
}

type oidcClient struct {
	cfg         OIDCConfig
	redirectURL string
	cookieName  string
	http        *http.Client
	startLimit  *keyedLimiter

	discoverMu sync.Mutex
	provider   *oidc.Provider
	verifier   *oidc.IDTokenVerifier

	mu      sync.Mutex
	pending map[string]oidcTxn
}

func newOIDCClient(cfg OIDCConfig, publicURL string, secure bool) *oidcClient {
	o := &oidcClient{
		cfg:         cfg,
		redirectURL: publicURL + oidcCallbackPath,
		cookieName:  "selfpush_oidc",
		http:        &http.Client{Timeout: oidcHTTPTimeout},
		startLimit:  newKeyedLimiter(6*time.Second, 20, 10000),
		pending:     map[string]oidcTxn{},
	}
	if secure {
		o.cookieName = "__Host-selfpush_oidc"
	}
	return o
}

func (o *oidcClient) put(key string, txn oidcTxn, now time.Time) bool {
	o.mu.Lock()
	defer o.mu.Unlock()
	if len(o.pending) >= oidcMaxPending {
		for k, v := range o.pending {
			if !now.Before(v.expires) {
				delete(o.pending, k)
			}
		}
		if len(o.pending) >= oidcMaxPending {
			return false
		}
	}
	o.pending[key] = txn
	return true
}

// take removes the transaction, so each authorization response is usable once.
func (o *oidcClient) take(key string, now time.Time) (oidcTxn, bool) {
	o.mu.Lock()
	defer o.mu.Unlock()
	txn, ok := o.pending[key]
	delete(o.pending, key)
	return txn, ok && now.Before(txn.expires)
}

// admission reports whether the groups admit the identity, and whether they
// make it an administrator.
func (o *oidcClient) admission(groups []string) (allowed, admin bool) {
	for _, g := range groups {
		admin = admin || slices.Contains(o.cfg.AdminGroups, g)
		allowed = allowed || slices.Contains(o.cfg.AllowedGroups, g)
	}
	return allowed || admin, admin
}

// discover fetches provider metadata once. Failures are not cached, so
// sign-in recovers when the provider comes back.
func (a *Auth) discover(ctx context.Context) (*oidc.Provider, *oidc.IDTokenVerifier, error) {
	o := a.oidc
	o.discoverMu.Lock()
	defer o.discoverMu.Unlock()
	if o.provider != nil {
		return o.provider, o.verifier, nil
	}
	ctx, cancel := context.WithTimeout(oidc.ClientContext(ctx, o.http), oidcHTTPTimeout)
	defer cancel()
	p, err := oidc.NewProvider(ctx, o.cfg.Issuer)
	if err != nil {
		return nil, nil, err
	}
	o.provider = p
	o.verifier = p.Verifier(&oidc.Config{
		ClientID:             o.cfg.ClientID,
		SupportedSigningAlgs: oidcSigningAlgs,
		Now:                  func() time.Time { return a.now() },
	})
	return o.provider, o.verifier, nil
}

// CheckOIDCProvider runs discovery once so configuration problems appear in
// the startup log. Sign-in keeps retrying discovery while it fails.
func (a *Auth) CheckOIDCProvider(ctx context.Context) {
	if a.oidc == nil {
		return
	}
	if _, _, err := a.discover(ctx); err != nil {
		a.logger.Warn("OIDC provider unavailable; sign-in will retry", "issuer", a.oidc.cfg.Issuer, "error", err)
		return
	}
	a.logger.Info("OIDC provider ready", "issuer", a.oidc.cfg.Issuer)
}

func (a *Auth) oauthConfig(p *oidc.Provider) *oauth2.Config {
	endpoint := p.Endpoint()
	endpoint.AuthStyle = oauth2.AuthStyleInHeader
	return &oauth2.Config{
		ClientID:     a.oidc.cfg.ClientID,
		ClientSecret: a.oidc.cfg.ClientSecret,
		Endpoint:     endpoint,
		RedirectURL:  a.oidc.redirectURL,
		Scopes:       []string{oidc.ScopeOpenID, "profile", "groups"},
	}
}

func (a *Auth) oidcFail(w http.ResponseWriter, status int, retry, message string) {
	a.render(w, status, oidcErrorTemplate, oidcErrorPage{Name: DisplayName, Error: message, Retry: retry})
}

func (a *Auth) handleOIDCLogin(w http.ResponseWriter, r *http.Request) {
	user, err := a.currentUser(r)
	if err != nil {
		a.serverError(w, "load session", err)
		return
	}
	if user != nil {
		http.Redirect(w, r, "/", http.StatusSeeOther)
		return
	}
	a.beginOIDC(w, r, oidcTxn{})
}

// handleOIDCLink starts linking the signed-in local account to an identity.
// Linking is only started from this site, so another site cannot attach an
// identity to the account unprompted.
func (a *Auth) handleOIDCLink(w http.ResponseWriter, r *http.Request) {
	if site := r.Header.Get("Sec-Fetch-Site"); site != "" && site != "same-origin" && site != "none" {
		a.oidcFail(w, http.StatusForbidden, "/", "Start linking from the Selfpush home page.")
		return
	}
	user, err := a.currentUser(r)
	if err != nil {
		a.serverError(w, "load session", err)
		return
	}
	if user == nil {
		http.Redirect(w, r, "/login", http.StatusSeeOther)
		return
	}
	a.beginOIDC(w, r, oidcTxn{linkUser: user.ID})
}

// beginOIDC redirects to the provider with a new transaction based on link.
func (a *Auth) beginOIDC(w http.ResponseWriter, r *http.Request, link oidcTxn) {
	retry := "/auth/oidc/login"
	switch {
	case link.linkUser != "":
		retry = "/auth/oidc/link"
	case link.linkInvite != "":
		retry = "/link"
	}
	now := a.now()
	if !a.oidc.startLimit.allow(clientIP(r), now) {
		w.Header().Set("Retry-After", "60")
		a.oidcFail(w, http.StatusTooManyRequests, retry, "Too many sign-in attempts. Wait a minute and try again.")
		return
	}
	p, _, err := a.discover(r.Context())
	if err != nil {
		a.logger.Warn("OIDC discovery failed", "issuer", a.oidc.cfg.Issuer, "error", err)
		a.oidcFail(w, http.StatusServiceUnavailable, retry, "Authelia is unreachable. Try again later.")
		return
	}
	txn := oidcTxn{
		state:      rand.Text(),
		nonce:      rand.Text(),
		verifier:   oauth2.GenerateVerifier(),
		linkUser:   link.linkUser,
		linkInvite: link.linkInvite,
		expires:    now.Add(oidcTxnTimeout),
	}
	key := rand.Text()
	if !a.oidc.put(key, txn, now) {
		a.oidcFail(w, http.StatusServiceUnavailable, retry, "Too many sign-ins are in progress. Try again in a few minutes.")
		return
	}
	// Lax, not Strict: the provider returns with a cross-site top-level GET.
	http.SetCookie(w, &http.Cookie{
		Name:     a.oidc.cookieName,
		Value:    key,
		Path:     "/",
		MaxAge:   int(oidcTxnTimeout / time.Second),
		HttpOnly: true,
		Secure:   a.secure,
		SameSite: http.SameSiteLaxMode,
	})
	http.Redirect(w, r, a.oauthConfig(p).AuthCodeURL(txn.state,
		oidc.Nonce(txn.nonce), oauth2.S256ChallengeOption(txn.verifier)), http.StatusSeeOther)
}

func (a *Auth) handleOIDCCallback(w http.ResponseWriter, r *http.Request) {
	var txn oidcTxn
	ok := false
	if c, err := r.Cookie(a.oidc.cookieName); err == nil {
		txn, ok = a.oidc.take(c.Value, a.now())
	}
	http.SetCookie(w, &http.Cookie{Name: a.oidc.cookieName, Path: "/", MaxAge: -1, HttpOnly: true, Secure: a.secure, SameSite: http.SameSiteLaxMode})
	retry := "/auth/oidc/login"
	if a.mode == LoginLocal {
		retry = "/"
	}
	ip := clientIP(r)
	q := r.URL.Query()
	if !ok || subtle.ConstantTimeCompare([]byte(q.Get("state")), []byte(txn.state)) != 1 {
		a.logger.Warn("OIDC callback rejected", "reason", "unknown, expired, or mismatched state", "remote", ip)
		a.oidcFail(w, http.StatusBadRequest, retry, "This sign-in attempt expired or was started in another browser. Start again.")
		return
	}
	// RFC 9207: a provider that names itself must be the configured one.
	if iss := q.Get("iss"); iss != "" && iss != a.oidc.cfg.Issuer {
		a.logger.Warn("OIDC callback rejected", "reason", "issuer mismatch", "remote", ip)
		a.oidcFail(w, http.StatusBadRequest, retry, "The sign-in response came from an unexpected provider.")
		return
	}
	if e := q.Get("error"); e != "" {
		a.logger.Info("OIDC provider declined sign-in", "error", truncate(e, 64), "remote", ip)
		a.oidcFail(w, http.StatusBadRequest, retry, "Authelia did not complete the sign-in.")
		return
	}
	id, err := a.verifyOIDC(r.Context(), q.Get("code"), txn)
	if errors.Is(err, errOIDCUnavailable) {
		a.logger.Warn("OIDC sign-in failed", "error", err, "remote", ip)
		a.oidcFail(w, http.StatusServiceUnavailable, retry, "Authelia is unreachable. Try again later.")
		return
	}
	if err != nil {
		a.logger.Warn("OIDC callback rejected", "reason", err, "remote", ip)
		a.oidcFail(w, http.StatusBadRequest, retry, "Authelia's response could not be verified. Start again.")
		return
	}
	allowed, admin := a.oidc.admission(id.groups)
	if !allowed {
		a.logger.Warn("OIDC identity not admitted", "remote", ip)
		a.oidcFail(w, http.StatusForbidden, "/", "Your Authelia account is not in a group allowed to use Selfpush.")
		return
	}
	if txn.linkUser != "" {
		a.linkOIDCIdentity(w, r, txn.linkUser, id)
		return
	}
	if txn.linkInvite != "" {
		a.finishLinkInvite(w, r, txn.linkInvite, id)
		return
	}
	a.signInOIDCIdentity(w, r, id, admin)
}

// verifyOIDC redeems the code and validates the ID token and UserInfo. The
// code itself is never logged.
func (a *Auth) verifyOIDC(ctx context.Context, code string, txn oidcTxn) (*oidcIdentity, error) {
	if code == "" {
		return nil, errors.New("missing authorization code")
	}
	p, verifier, err := a.discover(ctx)
	if err != nil {
		return nil, fmt.Errorf("%w: discovery: %v", errOIDCUnavailable, err)
	}
	ctx, cancel := context.WithTimeout(oidc.ClientContext(ctx, a.oidc.http), oidcHTTPTimeout)
	defer cancel()
	token, err := a.oauthConfig(p).Exchange(ctx, code, oauth2.VerifierOption(txn.verifier))
	if err != nil {
		if re, ok := errors.AsType[*oauth2.RetrieveError](err); ok {
			return nil, fmt.Errorf("token request rejected: %s", truncate(re.ErrorCode, 64))
		}
		return nil, fmt.Errorf("%w: token request: %v", errOIDCUnavailable, err)
	}
	raw, _ := token.Extra("id_token").(string)
	if raw == "" {
		return nil, errors.New("token response has no ID token")
	}
	idToken, err := verifier.Verify(ctx, raw)
	if err != nil {
		return nil, fmt.Errorf("ID token: %w", err)
	}
	if idToken.Subject == "" {
		return nil, errors.New("ID token has no subject")
	}
	if subtle.ConstantTimeCompare([]byte(idToken.Nonce), []byte(txn.nonce)) != 1 {
		return nil, errors.New("ID token nonce mismatch")
	}
	if idToken.AccessTokenHash != "" {
		if err := idToken.VerifyAccessToken(token.AccessToken); err != nil {
			return nil, fmt.Errorf("ID token: %w", err)
		}
	}
	info, err := p.UserInfo(ctx, oauth2.StaticTokenSource(token))
	if err != nil {
		return nil, fmt.Errorf("UserInfo: %w", err)
	}
	if info.Subject != idToken.Subject {
		return nil, errors.New("UserInfo subject does not match the ID token")
	}
	var claims struct {
		PreferredUsername string   `json:"preferred_username"`
		Groups            []string `json:"groups"`
	}
	if err := info.Claims(&claims); err != nil {
		return nil, fmt.Errorf("UserInfo claims: %w", err)
	}
	return &oidcIdentity{subject: idToken.Subject, username: claims.PreferredUsername, groups: claims.Groups}, nil
}

// signInOIDCIdentity maps (issuer, subject) to an account, creating one for
// an admitted identity seen for the first time. Email is never used.
func (a *Auth) signInOIDCIdentity(w http.ResponseWriter, r *http.Request, id *oidcIdentity, admin bool) {
	ctx := r.Context()
	issuer := a.oidc.cfg.Issuer
	manageAdmin := len(a.oidc.cfg.AdminGroups) > 0
	var username string
	created := false
	err := a.startSession(ctx, w, r, func(tx *sql.Tx) (string, error) {
		now := a.now().Unix()
		var userID string
		err := tx.QueryRowContext(ctx, "UPDATE identities SET last_login_at = ? WHERE issuer = ? AND subject = ? RETURNING user_id",
			now, issuer, id.subject).Scan(&userID)
		if errors.Is(err, sql.ErrNoRows) {
			if username, err = freeUsername(ctx, tx, id.username); err != nil {
				return "", err
			}
			userID, created = rand.Text(), true
			if _, err := tx.ExecContext(ctx, "INSERT INTO users (id, username, password_hash, is_admin, created_at, updated_at) VALUES (?, ?, '', ?, ?, ?)",
				userID, username, admin, now, now); err != nil {
				return "", err
			}
			if _, err := tx.ExecContext(ctx, "INSERT INTO identities (issuer, subject, user_id, created_at, last_login_at) VALUES (?, ?, ?, ?, ?)",
				issuer, id.subject, userID, now, now); err != nil {
				return "", err
			}
			detail := "first Authelia sign-in"
			if admin {
				detail += "; administrator by group"
			}
			return userID, a.audit(ctx, tx, actor{id: userID, name: username, remote: clientIP(r)}, "account.create", userID, username, detail)
		}
		if err != nil {
			return "", err
		}
		var disabled bool
		if err := tx.QueryRowContext(ctx, "SELECT disabled_at IS NOT NULL FROM users WHERE id = ?", userID).Scan(&disabled); err != nil {
			return "", err
		}
		if disabled {
			return "", errAccountDisabled
		}
		if err := tx.QueryRowContext(ctx, "SELECT username FROM users WHERE id = ?", userID).Scan(&username); err != nil {
			return "", err
		}
		if manageAdmin {
			res, err := tx.ExecContext(ctx, "UPDATE users SET is_admin = ?, updated_at = ? WHERE id = ? AND is_admin != ?", admin, now, userID, admin)
			if err != nil {
				return "", err
			}
			if n, err := res.RowsAffected(); err != nil || n == 0 {
				return userID, err
			}
			action := "account.admin.revoke"
			if admin {
				action = "account.admin.grant"
			}
			return userID, a.audit(ctx, tx, actor{id: userID, name: username, remote: clientIP(r)}, action, userID, username, "Authelia group membership")
		}
		return userID, nil
	})
	if errors.Is(err, errAccountDisabled) {
		a.logger.Warn("OIDC login rejected", "reason", "account disabled", "remote", clientIP(r))
		a.oidcFail(w, http.StatusForbidden, "/", "This Selfpush account is disabled. Ask an administrator.")
		return
	}
	if err != nil {
		a.serverError(w, "OIDC sign-in", err)
		return
	}
	a.logger.Info("OIDC login succeeded", "user", username, "created", created, "remote", clientIP(r))
	http.Redirect(w, r, "/", http.StatusSeeOther)
}

// linkOIDCIdentity attaches a verified identity to the signed-in account that
// started the link. It keeps the current session rather than starting one.
func (a *Auth) linkOIDCIdentity(w http.ResponseWriter, r *http.Request, linkUser string, id *oidcIdentity) {
	ctx := r.Context()
	user, err := a.currentUser(r)
	if err != nil {
		a.serverError(w, "load session", err)
		return
	}
	if user == nil || user.ID != linkUser {
		a.oidcFail(w, http.StatusForbidden, "/", "Your Selfpush session changed during linking. Sign in and start again.")
		return
	}
	issuer := a.oidc.cfg.Issuer
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		a.serverError(w, "link identity", err)
		return
	}
	defer tx.Rollback()
	var owner, existing string
	err = tx.QueryRowContext(ctx, "SELECT user_id FROM identities WHERE issuer = ? AND subject = ?", issuer, id.subject).Scan(&owner)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		a.serverError(w, "link identity", err)
		return
	}
	switch {
	case owner == user.ID:
		http.Redirect(w, r, "/", http.StatusSeeOther)
		return
	case owner != "":
		a.logger.Warn("OIDC link rejected", "reason", "identity linked to another account", "user", user.Username)
		a.oidcFail(w, http.StatusConflict, "/", "This Authelia account is already linked to another Selfpush account.")
		return
	}
	err = tx.QueryRowContext(ctx, "SELECT subject FROM identities WHERE issuer = ? AND user_id = ?", issuer, user.ID).Scan(&existing)
	if err == nil {
		a.oidcFail(w, http.StatusConflict, "/", "Your Selfpush account is already linked to a different Authelia account.")
		return
	} else if !errors.Is(err, sql.ErrNoRows) {
		a.serverError(w, "link identity", err)
		return
	}
	if _, err := tx.ExecContext(ctx, "INSERT INTO identities (issuer, subject, user_id, created_at) VALUES (?, ?, ?, ?)",
		issuer, id.subject, user.ID, a.now().Unix()); err != nil {
		a.serverError(w, "link identity", err)
		return
	}
	if err := a.audit(ctx, tx, actor{id: user.ID, name: user.Username, remote: clientIP(r)},
		"identity.link", user.ID, user.Username, "self-service"); err != nil {
		a.serverError(w, "link identity", err)
		return
	}
	if err := tx.Commit(); err != nil {
		a.serverError(w, "link identity", err)
		return
	}
	a.logger.Warn("OIDC identity linked", "user", user.Username, "remote", clientIP(r))
	http.Redirect(w, r, "/", http.StatusSeeOther)
}

// linkState is "linked" or "available" for a signed-in account in local mode
// with a provider configured, and empty otherwise.
func (a *Auth) linkState(ctx context.Context, user *User) (string, error) {
	if a.oidc == nil || a.mode != LoginLocal || user == nil {
		return "", nil
	}
	var linked bool
	err := a.db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM identities WHERE issuer = ? AND user_id = ?)",
		a.oidc.cfg.Issuer, user.ID).Scan(&linked)
	if err != nil || !linked {
		return "available", err
	}
	return "linked", nil
}

// freeUsername derives an unused username from the provider's preferred one.
func freeUsername(ctx context.Context, tx *sql.Tx, preferred string) (string, error) {
	base := normalizeUsername(preferred)
	if !validUsername(base) {
		base = "user"
	}
	for i := 1; i <= 1000; i++ {
		name := base
		if i > 1 {
			suffix := fmt.Sprintf("-%d", i)
			name = base[:min(len(base), maxUsernameLen-len(suffix))] + suffix
		}
		var taken bool
		if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM users WHERE username = ?)", name).Scan(&taken); err != nil {
			return "", err
		}
		if !taken {
			return name, nil
		}
	}
	return "", errors.New("no free username")
}

func truncate(s string, n int) string {
	if len(s) > n {
		return s[:n]
	}
	return s
}

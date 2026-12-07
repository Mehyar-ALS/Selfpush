package app

import (
	"bytes"
	"context"
	"crypto/rand"
	"database/sql"
	"errors"
	"html/template"
	"net"
	"net/http"
	"time"
)

const maxFormBytes = 8 << 10

var errSetupConflict = errors.New("an account already exists")

var (
	loginTemplate = template.Must(template.ParseFS(assets, "web/login.html"))
	setupTemplate = template.Must(template.ParseFS(assets, "web/setup.html"))
)

type loginPage struct {
	Name, Username, Error string
	Setup                 string
	OIDC                  bool
}

type setupPage struct {
	Name, Username, Error string
	Reset                 bool
}

func (a *Auth) register(mux *http.ServeMux) {
	mux.HandleFunc("GET /login", a.handleLoginPage)
	mux.HandleFunc("POST /logout", a.handleLogout)
	// Password sign-in and setup exist only in local mode; OIDC mode never
	// falls back to them, even while the provider is unreachable.
	if a.mode == LoginLocal {
		mux.HandleFunc("POST /login", a.handleLogin)
		mux.HandleFunc("GET /setup", a.handleSetupPage)
		mux.HandleFunc("POST /setup", a.handleSetup)
	}
	if a.oidc != nil {
		mux.HandleFunc("GET "+oidcCallbackPath, a.handleOIDCCallback)
		if a.mode == LoginOIDC {
			mux.HandleFunc("GET /auth/oidc/login", a.handleOIDCLogin)
		} else {
			mux.HandleFunc("GET /auth/oidc/link", a.handleOIDCLink)
		}
	}
	mux.HandleFunc("GET /api/v1/me", a.handleMe)
	a.registerDevices(mux)
	a.registerAdmin(mux)
	a.registerAccount(mux)
	a.registerUI(mux)
}

func (a *Auth) currentUser(r *http.Request) (*User, error) {
	c, err := r.Cookie(a.cookieName)
	if err != nil {
		return nil, nil
	}
	return a.userForToken(r.Context(), c.Value)
}

func (a *Auth) setupName() string {
	switch kind, _ := a.pendingSetup(); kind {
	case setupBootstrap:
		return "bootstrap"
	case setupReset:
		return "reset"
	}
	return ""
}

func (a *Auth) handleLoginPage(w http.ResponseWriter, r *http.Request) {
	user, err := a.currentUser(r)
	if err != nil {
		a.serverError(w, "load session", err)
		return
	}
	if user != nil {
		http.Redirect(w, r, "/", http.StatusSeeOther)
		return
	}
	a.render(w, http.StatusOK, loginTemplate, loginPage{Name: DisplayName, Setup: a.setupName(), OIDC: a.mode == LoginOIDC})
}

func (a *Auth) handleLogin(w http.ResponseWriter, r *http.Request) {
	page := loginPage{Name: DisplayName, Setup: a.setupName()}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	if err := r.ParseForm(); err != nil {
		page.Error = "The sign-in form could not be read."
		a.render(w, http.StatusBadRequest, loginTemplate, page)
		return
	}
	page.Username = normalizeUsername(r.PostForm.Get("username"))
	if len(page.Username) > maxUsernameLen {
		page.Username = page.Username[:maxUsernameLen]
	}
	ip := clientIP(r)
	now := a.now()
	if !a.ipLimit.allow(ip, now) || !a.userLimit.allow(page.Username, now) {
		a.logger.Warn("login rate limited", "remote", ip)
		w.Header().Set("Retry-After", "60")
		page.Error = "Too many sign-in attempts. Wait a minute and try again."
		a.render(w, http.StatusTooManyRequests, loginTemplate, page)
		return
	}
	user, err := a.authenticate(r.Context(), page.Username, r.PostForm.Get("password"))
	if err != nil {
		a.serverError(w, "authenticate", err)
		return
	}
	if user == nil {
		a.logger.Info("login failed", "remote", ip)
		page.Error = "Incorrect username or password."
		a.render(w, http.StatusUnauthorized, loginTemplate, page)
		return
	}
	a.userLimit.reset(page.Username)
	if err := a.startSession(r.Context(), w, r, func(*sql.Tx) (string, error) { return user.ID, nil }); err != nil {
		a.serverError(w, "create session", err)
		return
	}
	a.logger.Info("login succeeded", "user", user.Username, "remote", ip)
	http.Redirect(w, r, "/", http.StatusSeeOther)
}

// startSession replaces any session presented by the request, so a session
// token fixed before authentication is never promoted. prepare runs in the
// same transaction and returns the user to sign in.
func (a *Auth) startSession(ctx context.Context, w http.ResponseWriter, r *http.Request,
	prepare func(*sql.Tx) (string, error)) error {
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	userID, err := prepare(tx)
	if err != nil {
		return err
	}
	if c, err := r.Cookie(a.cookieName); err == nil {
		if err := deleteSession(ctx, tx, c.Value); err != nil {
			return err
		}
	}
	if err := a.deleteExpiredSessions(ctx, tx); err != nil {
		return err
	}
	token, err := a.createSession(ctx, tx, userID)
	if err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	a.setCookie(w, token, int(sessionAbsoluteTimeout/time.Second))
	return nil
}

func (a *Auth) setCookie(w http.ResponseWriter, value string, maxAge int) {
	http.SetCookie(w, &http.Cookie{
		Name:     a.cookieName,
		Value:    value,
		Path:     "/",
		MaxAge:   maxAge,
		HttpOnly: true,
		Secure:   a.secure,
		SameSite: http.SameSiteLaxMode,
	})
}

func (a *Auth) handleLogout(w http.ResponseWriter, r *http.Request) {
	if c, err := r.Cookie(a.cookieName); err == nil {
		if err := deleteSession(r.Context(), a.db, c.Value); err != nil {
			a.serverError(w, "delete session", err)
			return
		}
		a.live.closeSession(string(hashSecret(c.Value)))
	}
	a.setCookie(w, "", -1)
	http.Redirect(w, r, "/", http.StatusSeeOther)
}

func (a *Auth) handleSetupPage(w http.ResponseWriter, r *http.Request) {
	kind, user := a.pendingSetup()
	if kind == setupNone {
		notFound(w)
		return
	}
	a.render(w, http.StatusOK, setupTemplate, setupPage{Name: DisplayName, Username: user, Reset: kind == setupReset})
}

func (a *Auth) handleSetup(w http.ResponseWriter, r *http.Request) {
	kind, resetUser := a.pendingSetup()
	if kind == setupNone {
		notFound(w)
		return
	}
	page := setupPage{Name: DisplayName, Username: resetUser, Reset: kind == setupReset}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	if err := r.ParseForm(); err != nil {
		page.Error = "The setup form could not be read."
		a.render(w, http.StatusBadRequest, setupTemplate, page)
		return
	}
	if kind == setupBootstrap {
		page.Username = normalizeUsername(r.PostForm.Get("username"))
		if !validUsername(page.Username) {
			page.Error = "Use 1-64 lowercase letters, digits, dots, hyphens, or underscores, starting with a letter or digit."
			a.render(w, http.StatusBadRequest, setupTemplate, page)
			return
		}
	}
	password := r.PostForm.Get("password")
	if problem := passwordProblem(page.Username, password, r.PostForm.Get("confirm")); problem != "" {
		page.Error = problem
		a.render(w, http.StatusBadRequest, setupTemplate, page)
		return
	}
	ip := clientIP(r)
	if !a.ipLimit.allow(ip, a.now()) {
		w.Header().Set("Retry-After", "60")
		page.Error = "Too many attempts. Wait a minute and try again."
		a.render(w, http.StatusTooManyRequests, setupTemplate, page)
		return
	}
	code := r.PostForm.Get("code")
	if !a.setupCodeMatches(kind, code) {
		a.logger.Warn("setup code rejected", "remote", ip)
		page.Error = "The setup code is incorrect or has already been used."
		a.render(w, http.StatusUnauthorized, setupTemplate, page)
		return
	}
	encoded, err := a.hash(r.Context(), password)
	if err != nil {
		a.serverError(w, "hash password", err)
		return
	}

	// Holding the lock across the transaction makes the code single-use.
	a.mu.Lock()
	defer a.mu.Unlock()
	if !a.setupCodeMatchesLocked(kind, code) {
		page.Error = "The setup code is incorrect or has already been used."
		a.render(w, http.StatusUnauthorized, setupTemplate, page)
		return
	}
	now := a.now().Unix()
	err = a.startSession(r.Context(), w, r, func(tx *sql.Tx) (string, error) {
		if kind == setupBootstrap {
			var users int
			if err := tx.QueryRowContext(r.Context(), "SELECT COUNT(*) FROM users").Scan(&users); err != nil {
				return "", err
			}
			if users > 0 {
				return "", errSetupConflict
			}
			userID := rand.Text()
			_, err := tx.ExecContext(r.Context(), "INSERT INTO users (id, username, password_hash, is_admin, created_at, updated_at) VALUES (?, ?, ?, 1, ?, ?)",
				userID, page.Username, encoded, now, now)
			if err != nil {
				return "", err
			}
			return userID, a.audit(r.Context(), tx, operator(ip), "account.create", userID, page.Username, "operator setup code; administrator")
		}
		var userID string
		if err := tx.QueryRowContext(r.Context(), "UPDATE users SET password_hash = ?, updated_at = ? WHERE username = ? RETURNING id",
			encoded, now, page.Username).Scan(&userID); err != nil {
			return "", err
		}
		if _, err := tx.ExecContext(r.Context(), "DELETE FROM sessions WHERE user_id = ?", userID); err != nil {
			return "", err
		}
		return userID, a.audit(r.Context(), tx, operator(ip), "account.password.reset", userID, page.Username, "operator setup code; sessions ended")
	})
	if errors.Is(err, errSetupConflict) {
		a.setupKind, a.setupUser, a.setupHash = setupNone, "", [32]byte{}
		notFound(w)
		return
	}
	if err != nil {
		a.serverError(w, "complete setup", err)
		return
	}
	a.setupKind, a.setupUser, a.setupHash = setupNone, "", [32]byte{}
	if kind == setupBootstrap {
		a.logger.Warn("administrator created; setup code consumed", "user", page.Username, "remote", ip)
	} else {
		a.logger.Warn("password reset completed and other sessions revoked; remove APP_PASSWORD_RESET_USER and restart",
			"user", page.Username, "remote", ip)
	}
	http.Redirect(w, r, "/", http.StatusSeeOther)
}

// handleMe identifies the caller: a web session, or a device bearer token.
func (a *Auth) handleMe(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	body := map[string]any{"username": p.user.Username, "is_admin": p.user.IsAdmin}
	if p.device != nil {
		body["device"] = toDeviceJSON(*p.device, p.device)
	}
	writeJSON(w, http.StatusOK, body)
}

func (a *Auth) render(w http.ResponseWriter, status int, tmpl *template.Template, data any) {
	var body bytes.Buffer
	if err := tmpl.Execute(&body, data); err != nil {
		a.serverError(w, "render page", err)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.WriteHeader(status)
	w.Write(body.Bytes())
}

func (a *Auth) serverError(w http.ResponseWriter, action string, err error) {
	a.logger.Error(action, "error", err)
	http.Error(w, "Internal server error", http.StatusInternalServerError)
}

func clientIP(r *http.Request) string {
	if host, _, err := net.SplitHostPort(r.RemoteAddr); err == nil {
		return host
	}
	return r.RemoteAddr
}

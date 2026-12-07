package app

import (
	"cmp"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"database/sql"
	"encoding/base32"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const (
	sessionIdleTimeout     = 7 * 24 * time.Hour
	sessionAbsoluteTimeout = 30 * 24 * time.Hour
	sessionTouchInterval   = time.Hour
	maxConcurrentHashes    = 2
)

type User struct {
	ID       string
	Username string
	IsAdmin  bool
}

type setupKind int

const (
	setupNone setupKind = iota
	setupBootstrap
	setupReset
)

// Auth implements accounts, sessions, operator setup codes, and optional
// OpenID Connect sign-in.
type Auth struct {
	db         *sql.DB
	logger     *slog.Logger
	publicURL  string
	cookieName string
	secure     bool
	params     argonParams
	hashSlots  chan struct{}
	dummyHash  func() string
	ipLimit    *keyedLimiter
	userLimit  *keyedLimiter
	// enrollLimit is keyed by user ID; exchangeLimit by client IP.
	enrollLimit   *keyedLimiter
	exchangeLimit *keyedLimiter
	// sendLimit is keyed by user ID.
	sendLimit *keyedLimiter
	live      *liveHub
	// outboxWake nudges RunOutbox when new hints are queued.
	outboxWake   chan struct{}
	pushClient   *http.Client
	allowPrivate bool
	// Attachment content lives in attachDir, named by upload ID.
	attachDir         string
	uploadMaxBytes    int64
	uploadRetention   time.Duration
	envelopeRetention time.Duration
	uploadSlots       chan struct{}
	downloadSlots     chan struct{}
	uploadMu          sync.Mutex
	activeUploads     map[string]bool
	now               func() time.Time
	mode              string
	// version is the server's release, shown beside its name.
	version string
	// settings are the startup settings shown read-only to administrators.
	settings []settingGroup
	// oidc is nil unless a provider is configured.
	oidc      *oidcClient
	mu        sync.Mutex
	setupKind setupKind
	setupUser string
	setupHash [sha256.Size]byte
}

type execer interface {
	ExecContext(ctx context.Context, query string, args ...any) (sql.Result, error)
}

// NewAuth prepares sign-in. In local mode with no accounts, or with a
// configured password reset, it logs a one-time setup code for the operator.
func NewAuth(ctx context.Context, db *sql.DB, cfg Config, logger *slog.Logger) (*Auth, error) {
	return newAuth(ctx, db, cfg, logger, defaultArgonParams)
}

func newAuth(ctx context.Context, db *sql.DB, cfg Config, logger *slog.Logger, params argonParams) (*Auth, error) {
	secure := strings.HasPrefix(cfg.PublicURL, "https://")
	a := &Auth{
		db:                db,
		logger:            logger,
		publicURL:         cfg.PublicURL,
		cookieName:        "selfpush_session",
		secure:            secure,
		params:            params,
		hashSlots:         make(chan struct{}, maxConcurrentHashes),
		ipLimit:           newKeyedLimiter(6*time.Second, 20, 10000),
		userLimit:         newKeyedLimiter(time.Minute, 5, 10000),
		enrollLimit:       newKeyedLimiter(30*time.Second, 5, 10000),
		exchangeLimit:     newKeyedLimiter(6*time.Second, 10, 10000),
		sendLimit:         newKeyedLimiter(2*time.Second, 30, 10000),
		live:              newLiveHub(),
		outboxWake:        make(chan struct{}, 1),
		pushClient:        newPushClient(cfg.PushAllowPrivateNetworks),
		allowPrivate:      cfg.PushAllowPrivateNetworks,
		attachDir:         filepath.Join(cfg.DataDir, "attachments"),
		uploadMaxBytes:    cmp.Or(cfg.UploadMaxBytes, defaultUploadMaxBytes),
		uploadRetention:   cmp.Or(cfg.UploadRetention, defaultUploadRetention),
		envelopeRetention: cmp.Or(cfg.EnvelopeRetention, defaultEnvelopeRetention),
		uploadSlots:       make(chan struct{}, maxUploadSlots),
		downloadSlots:     make(chan struct{}, maxDownloadSlots),
		activeUploads:     map[string]bool{},
		now:               time.Now,
		mode:              cfg.LoginMode,
		settings:          configSettings(cfg),
	}
	if secure {
		a.cookieName = "__Host-selfpush_session"
	}
	if cfg.OIDC != nil {
		a.oidc = newOIDCClient(*cfg.OIDC, cfg.PublicURL, secure)
	}
	a.dummyHash = sync.OnceValue(func() string { return hashPassword(params, rand.Text()) })
	if err := a.deleteExpiredSessions(ctx, db); err != nil {
		return nil, fmt.Errorf("delete expired sessions: %w", err)
	}
	if a.mode == LoginOIDC {
		if len(cfg.OIDC.AdminGroups) == 0 {
			logger.Warn("APP_OIDC_ADMIN_GROUPS is empty; accounts created by OIDC sign-in are never administrators")
		}
		return a, nil
	}
	setupURL := cfg.PublicURL + "/setup"
	if cfg.PasswordResetUser != "" {
		var exists bool
		if err := db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM users WHERE username = ?)", cfg.PasswordResetUser).Scan(&exists); err != nil {
			return nil, fmt.Errorf("look up password reset user: %w", err)
		}
		if !exists {
			return nil, fmt.Errorf("APP_PASSWORD_RESET_USER: account %q does not exist", cfg.PasswordResetUser)
		}
		code := a.beginSetup(setupReset, cfg.PasswordResetUser)
		logger.Warn("password reset code issued; open the setup page, enter the code, then remove APP_PASSWORD_RESET_USER",
			"user", cfg.PasswordResetUser, "setup_url", setupURL, "setup_code", code)
		return a, nil
	}
	var users int
	if err := db.QueryRowContext(ctx, "SELECT COUNT(*) FROM users").Scan(&users); err != nil {
		return nil, fmt.Errorf("count users: %w", err)
	}
	if users == 0 {
		code := a.beginSetup(setupBootstrap, "")
		logger.Warn("no administrator exists; open the setup page and enter this one-time code",
			"setup_url", setupURL, "setup_code", code)
	}
	return a, nil
}

// newCode returns a random 160-bit base32 code, plain and in dash-separated
// groups of four for display.
func newCode() (plain, grouped string) {
	raw := make([]byte, 20)
	rand.Read(raw)
	plain = base32.StdEncoding.EncodeToString(raw)
	groups := make([]string, 0, len(plain)/4)
	for i := 0; i < len(plain); i += 4 {
		groups = append(groups, plain[i:i+4])
	}
	return plain, strings.Join(groups, "-")
}

// normalizeCode accepts codes typed with any case, spaces, or dashes.
func normalizeCode(code string) string {
	return strings.ToUpper(strings.NewReplacer("-", "", " ", "").Replace(strings.TrimSpace(code)))
}

func (a *Auth) beginSetup(kind setupKind, user string) string {
	code, grouped := newCode()
	a.mu.Lock()
	defer a.mu.Unlock()
	a.setupKind, a.setupUser, a.setupHash = kind, user, sha256.Sum256([]byte(code))
	return grouped
}

func (a *Auth) pendingSetup() (setupKind, string) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.setupKind, a.setupUser
}

// setupCodeMatchesLocked must be called with a.mu held.
func (a *Auth) setupCodeMatchesLocked(kind setupKind, code string) bool {
	sum := sha256.Sum256([]byte(normalizeCode(code)))
	return a.setupKind == kind && kind != setupNone && subtle.ConstantTimeCompare(sum[:], a.setupHash[:]) == 1
}

func (a *Auth) setupCodeMatches(kind setupKind, code string) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.setupCodeMatchesLocked(kind, code)
}

func (a *Auth) hash(ctx context.Context, password string) (string, error) {
	if err := a.acquireHashSlot(ctx); err != nil {
		return "", err
	}
	defer func() { <-a.hashSlots }()
	return hashPassword(a.params, password), nil
}

func (a *Auth) acquireHashSlot(ctx context.Context) error {
	select {
	case a.hashSlots <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// authenticate verifies credentials, spending equal work for unknown and
// disabled users.
func (a *Auth) authenticate(ctx context.Context, username, password string) (*User, error) {
	var user User
	var encoded string
	err := a.db.QueryRowContext(ctx, "SELECT id, username, is_admin, password_hash FROM users WHERE username = ? AND disabled_at IS NULL", username).
		Scan(&user.ID, &user.Username, &user.IsAdmin, &encoded)
	found := err == nil
	// Accounts created by OIDC sign-in have no password.
	if errors.Is(err, sql.ErrNoRows) || (found && encoded == "") {
		found, encoded = false, a.dummyHash()
	} else if err != nil {
		return nil, err
	}
	if err := a.acquireHashSlot(ctx); err != nil {
		return nil, err
	}
	match, err := checkPassword(encoded, password)
	<-a.hashSlots
	if err != nil || !found || !match {
		return nil, err
	}
	return &user, nil
}

func (a *Auth) deleteExpiredSessions(ctx context.Context, db execer) error {
	now := a.now()
	_, err := db.ExecContext(ctx, "DELETE FROM sessions WHERE expires_at <= ? OR last_seen_at <= ?",
		now.Unix(), now.Add(-sessionIdleTimeout).Unix())
	return err
}

// createSession stores a new session and returns its bearer token.
func (a *Auth) createSession(ctx context.Context, db execer, userID string) (string, error) {
	token := rand.Text()
	sum := sha256.Sum256([]byte(token))
	now := a.now()
	_, err := db.ExecContext(ctx, "INSERT INTO sessions (token_hash, user_id, created_at, last_seen_at, expires_at) VALUES (?, ?, ?, ?, ?)",
		sum[:], userID, now.Unix(), now.Unix(), now.Add(sessionAbsoluteTimeout).Unix())
	return token, err
}

func (a *Auth) userForToken(ctx context.Context, token string) (*User, error) {
	if token == "" || len(token) > 128 {
		return nil, nil
	}
	sum := sha256.Sum256([]byte(token))
	now := a.now()
	var user User
	var lastSeen int64
	err := a.db.QueryRowContext(ctx, `SELECT u.id, u.username, u.is_admin, s.last_seen_at
		FROM sessions s JOIN users u ON u.id = s.user_id
		WHERE s.token_hash = ? AND s.expires_at > ? AND s.last_seen_at > ? AND u.disabled_at IS NULL`,
		sum[:], now.Unix(), now.Add(-sessionIdleTimeout).Unix()).
		Scan(&user.ID, &user.Username, &user.IsAdmin, &lastSeen)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if now.Sub(time.Unix(lastSeen, 0)) >= sessionTouchInterval {
		if _, err := a.db.ExecContext(ctx, "UPDATE sessions SET last_seen_at = ? WHERE token_hash = ?", now.Unix(), sum[:]); err != nil {
			return nil, err
		}
	}
	return &user, nil
}

func deleteSession(ctx context.Context, db execer, token string) error {
	if token == "" {
		return nil
	}
	sum := sha256.Sum256([]byte(token))
	_, err := db.ExecContext(ctx, "DELETE FROM sessions WHERE token_hash = ?", sum[:])
	return err
}

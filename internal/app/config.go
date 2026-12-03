package app

import (
	"fmt"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

const DisplayName = "Selfpush"

const (
	LoginLocal    = "local"
	LoginOIDC     = "oidc"
	LoginDisabled = "disabled"
)

type Config struct {
	ListenAddr string
	PublicURL  string
	DataDir    string
	LoginMode  string
	// PasswordResetUser, when set, issues a one-time password reset code for
	// that existing account at startup.
	PasswordResetUser string
	// OIDC is nil unless an OpenID Connect provider is configured. In local
	// mode it only enables linking signed-in accounts to provider identities.
	OIDC *OIDCConfig
	// PushAllowPrivateNetworks lets push hints go to UnifiedPush endpoints on
	// private, loopback, or link-local addresses, and over plain HTTP.
	PushAllowPrivateNetworks bool
	// UploadMaxBytes bounds one file; UploadRetention is how long an attached
	// file's content is kept before it is deleted.
	UploadMaxBytes  int64
	UploadRetention time.Duration
	// EnvelopeRetention is the longest an encrypted envelope waits for its
	// recipient before it is deleted.
	EnvelopeRetention time.Duration
}

type OIDCConfig struct {
	Issuer       string
	ClientID     string
	ClientSecret string
	// AllowedGroups and AdminGroups admit a provider identity; AdminGroups
	// also decides administrator status at each sign-in.
	AllowedGroups []string
	AdminGroups   []string
}

func LoadConfig(getenv func(string) string) (Config, error) {
	value := func(key, fallback string) string {
		if v := getenv(key); v != "" {
			return v
		}
		return fallback
	}
	cfg := Config{
		ListenAddr: value("APP_LISTEN_ADDR", ":8080"),
		PublicURL:  value("APP_PUBLIC_URL", "http://localhost:8080"),
		DataDir:    value("APP_DATA_DIR", "data"),
		LoginMode:  value("APP_LOGIN_MODE", LoginLocal),
	}
	switch cfg.LoginMode {
	case LoginLocal, LoginOIDC, LoginDisabled:
	default:
		return Config{}, fmt.Errorf("APP_LOGIN_MODE must be local, oidc, or disabled")
	}
	if reset := getenv("APP_PASSWORD_RESET_USER"); reset != "" {
		if cfg.LoginMode != LoginLocal {
			return Config{}, fmt.Errorf("APP_PASSWORD_RESET_USER requires APP_LOGIN_MODE=local")
		}
		cfg.PasswordResetUser = normalizeUsername(reset)
		if !validUsername(cfg.PasswordResetUser) {
			return Config{}, fmt.Errorf("APP_PASSWORD_RESET_USER is not a valid username")
		}
	}
	if v := getenv("APP_PUSH_ALLOW_PRIVATE_NETWORKS"); v != "" {
		allow, err := strconv.ParseBool(v)
		if err != nil {
			return Config{}, fmt.Errorf("APP_PUSH_ALLOW_PRIVATE_NETWORKS must be true or false")
		}
		cfg.PushAllowPrivateNetworks = allow
	}
	maxMB, err := intSetting(getenv, "APP_UPLOAD_MAX_MB", 100, 1, 10240)
	if err != nil {
		return Config{}, err
	}
	days, err := intSetting(getenv, "APP_UPLOAD_RETENTION_DAYS", 30, 1, 3650)
	if err != nil {
		return Config{}, err
	}
	cfg.UploadMaxBytes, cfg.UploadRetention = int64(maxMB)<<20, time.Duration(days)*24*time.Hour
	envelopeDays, err := intSetting(getenv, "APP_ENVELOPE_RETENTION_DAYS", 7, 1, 30)
	if err != nil {
		return Config{}, err
	}
	cfg.EnvelopeRetention = time.Duration(envelopeDays) * 24 * time.Hour
	if err := ValidateListenAddr(cfg.ListenAddr); err != nil {
		return Config{}, err
	}
	u, err := url.Parse(cfg.PublicURL)
	if err != nil || u.Hostname() == "" || u.User != nil || u.RawQuery != "" ||
		u.ForceQuery || u.Fragment != "" || (u.Path != "" && u.Path != "/") ||
		(u.Scheme != "http" && u.Scheme != "https") || u.Opaque != "" {
		return Config{}, fmt.Errorf("APP_PUBLIC_URL must be an absolute http(s) origin without credentials, path, query, or fragment")
	}
	if port := u.Port(); port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 {
			return Config{}, fmt.Errorf("APP_PUBLIC_URL port must be between 1 and 65535")
		}
	}
	if u.Scheme == "http" && !isLoopback(u.Hostname()) {
		return Config{}, fmt.Errorf("APP_PUBLIC_URL requires HTTPS except on loopback")
	}
	cfg.PublicURL = u.Scheme + "://" + u.Host
	cfg.DataDir, err = filepath.Abs(cfg.DataDir)
	if err != nil {
		return Config{}, fmt.Errorf("APP_DATA_DIR: %w", err)
	}
	if cfg.OIDC, err = loadOIDCConfig(getenv, cfg.LoginMode); err != nil {
		return Config{}, err
	}
	return cfg, nil
}

func loadOIDCConfig(getenv func(string) string, mode string) (*OIDCConfig, error) {
	issuer := strings.TrimSpace(getenv("APP_OIDC_ISSUER"))
	if issuer == "" {
		if mode == LoginOIDC {
			return nil, fmt.Errorf("APP_LOGIN_MODE=oidc requires APP_OIDC_ISSUER")
		}
		return nil, nil
	}
	if mode == LoginDisabled {
		return nil, fmt.Errorf("APP_OIDC_ISSUER requires APP_LOGIN_MODE=local or oidc")
	}
	u, err := url.Parse(issuer)
	if err != nil || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.ForceQuery ||
		u.Fragment != "" || u.Opaque != "" || (u.Scheme != "https" && !(u.Scheme == "http" && isLoopback(u.Hostname()))) {
		return nil, fmt.Errorf("APP_OIDC_ISSUER must be an absolute HTTPS URL without credentials, query, or fragment")
	}
	// Issuers are compared exactly; an origin-only issuer has no trailing slash.
	if u.Path == "/" {
		issuer = strings.TrimSuffix(issuer, "/")
	}
	o := &OIDCConfig{
		Issuer:        issuer,
		ClientID:      strings.TrimSpace(getenv("APP_OIDC_CLIENT_ID")),
		AllowedGroups: splitList(getenv("APP_OIDC_ALLOWED_GROUPS")),
		AdminGroups:   splitList(getenv("APP_OIDC_ADMIN_GROUPS")),
	}
	if o.ClientID == "" {
		return nil, fmt.Errorf("APP_OIDC_CLIENT_ID is required with APP_OIDC_ISSUER")
	}
	secret, secretFile := getenv("APP_OIDC_CLIENT_SECRET"), getenv("APP_OIDC_CLIENT_SECRET_FILE")
	switch {
	case secret != "" && secretFile != "":
		return nil, fmt.Errorf("set only one of APP_OIDC_CLIENT_SECRET and APP_OIDC_CLIENT_SECRET_FILE")
	case secretFile != "":
		b, err := os.ReadFile(secretFile)
		if err != nil {
			return nil, fmt.Errorf("APP_OIDC_CLIENT_SECRET_FILE: %w", err)
		}
		secret = string(b)
	}
	if o.ClientSecret = strings.TrimSpace(secret); o.ClientSecret == "" {
		return nil, fmt.Errorf("APP_OIDC_CLIENT_SECRET or APP_OIDC_CLIENT_SECRET_FILE is required with APP_OIDC_ISSUER")
	}
	if len(o.AllowedGroups) == 0 && len(o.AdminGroups) == 0 {
		return nil, fmt.Errorf("APP_OIDC_ALLOWED_GROUPS or APP_OIDC_ADMIN_GROUPS must name at least one group")
	}
	return o, nil
}

// intSetting reads an optional whole-number setting within [lo, hi].
func intSetting(getenv func(string) string, key string, fallback, lo, hi int) (int, error) {
	v := getenv(key)
	if v == "" {
		return fallback, nil
	}
	n, err := strconv.Atoi(v)
	if err != nil || n < lo || n > hi {
		return 0, fmt.Errorf("%s must be a whole number from %d to %d", key, lo, hi)
	}
	return n, nil
}

func splitList(s string) []string {
	var out []string
	for item := range strings.SplitSeq(s, ",") {
		if item = strings.TrimSpace(item); item != "" {
			out = append(out, item)
		}
	}
	return out
}

func isLoopback(host string) bool {
	ip := net.ParseIP(host)
	return host == "localhost" || (ip != nil && ip.IsLoopback())
}

func ValidateListenAddr(addr string) error {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return fmt.Errorf("APP_LISTEN_ADDR must be an IP address and port: %w", err)
	}
	n, err := strconv.Atoi(port)
	if err != nil || n < 1 || n > 65535 || (host != "" && net.ParseIP(host) == nil) {
		return fmt.Errorf("APP_LISTEN_ADDR must use a numeric port (1-65535) and an IP address or empty host")
	}
	return nil
}

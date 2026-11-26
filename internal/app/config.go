package app

import (
	"fmt"
	"net"
	"net/url"
	"path/filepath"
	"strconv"
)

const DisplayName = "Selfpush"

const (
	LoginLocal    = "local"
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
	case LoginLocal, LoginDisabled:
	case "oidc":
		return Config{}, fmt.Errorf("APP_LOGIN_MODE: oidc is not implemented yet; use local or disabled")
	default:
		return Config{}, fmt.Errorf("APP_LOGIN_MODE must be local or disabled")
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
	if u.Scheme == "http" {
		ip := net.ParseIP(u.Hostname())
		if u.Hostname() != "localhost" && (ip == nil || !ip.IsLoopback()) {
			return Config{}, fmt.Errorf("APP_PUBLIC_URL requires HTTPS except on loopback")
		}
	}
	cfg.PublicURL = u.Scheme + "://" + u.Host
	cfg.DataDir, err = filepath.Abs(cfg.DataDir)
	if err != nil {
		return Config{}, fmt.Errorf("APP_DATA_DIR: %w", err)
	}
	return cfg, nil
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

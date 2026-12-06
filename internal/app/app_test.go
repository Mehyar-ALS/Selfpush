package app

import (
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestConfig(t *testing.T) {
	secretFile := filepath.Join(t.TempDir(), "secret")
	if err := os.WriteFile(secretFile, []byte("file-secret\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	oidcEnv := func(extra ...string) map[string]string {
		env := map[string]string{
			"APP_LOGIN_MODE":          "oidc",
			"APP_OIDC_ISSUER":         "https://auth.example.com/",
			"APP_OIDC_CLIENT_ID":      "selfpush",
			"APP_OIDC_CLIENT_SECRET":  "secret",
			"APP_OIDC_ALLOWED_GROUPS": "selfpush",
		}
		for i := 0; i+1 < len(extra); i += 2 {
			env[extra[i]] = extra[i+1]
		}
		return env
	}
	for _, tc := range []struct {
		name string
		env  map[string]string
		fail bool
	}{
		{name: "defaults"},
		{name: "https", env: map[string]string{"APP_PUBLIC_URL": "https://push.example.com", "APP_LISTEN_ADDR": "[::]:9090"}},
		{name: "loopback", env: map[string]string{"APP_PUBLIC_URL": "http://127.0.0.1:8080"}},
		{name: "local", env: map[string]string{"APP_LOGIN_MODE": "local"}},
		{name: "disabled", env: map[string]string{"APP_LOGIN_MODE": "disabled"}},
		{name: "invalid mode", env: map[string]string{"APP_LOGIN_MODE": "password"}, fail: true},
		{name: "reset user", env: map[string]string{"APP_PASSWORD_RESET_USER": "Admin"}},
		{name: "invalid reset user", env: map[string]string{"APP_PASSWORD_RESET_USER": "bad name"}, fail: true},
		{name: "reset without local login", env: map[string]string{"APP_LOGIN_MODE": "disabled", "APP_PASSWORD_RESET_USER": "admin"}, fail: true},
		{name: "oidc without issuer", env: map[string]string{"APP_LOGIN_MODE": "oidc"}, fail: true},
		{name: "oidc", env: oidcEnv()},
		{name: "oidc settings in local mode", env: oidcEnv("APP_LOGIN_MODE", "local")},
		{name: "oidc secret file", env: oidcEnv("APP_OIDC_CLIENT_SECRET", "", "APP_OIDC_CLIENT_SECRET_FILE", secretFile)},
		{name: "oidc missing secret file", env: oidcEnv("APP_OIDC_CLIENT_SECRET", "", "APP_OIDC_CLIENT_SECRET_FILE", secretFile+"-missing"), fail: true},
		{name: "oidc two secrets", env: oidcEnv("APP_OIDC_CLIENT_SECRET_FILE", secretFile), fail: true},
		{name: "oidc no secret", env: oidcEnv("APP_OIDC_CLIENT_SECRET", " "), fail: true},
		{name: "oidc no client", env: oidcEnv("APP_OIDC_CLIENT_ID", ""), fail: true},
		{name: "oidc no groups", env: oidcEnv("APP_OIDC_ALLOWED_GROUPS", " , "), fail: true},
		{name: "oidc admin groups only", env: oidcEnv("APP_OIDC_ALLOWED_GROUPS", "", "APP_OIDC_ADMIN_GROUPS", "admins")},
		{name: "oidc plaintext issuer", env: oidcEnv("APP_OIDC_ISSUER", "http://auth.example.com"), fail: true},
		{name: "oidc loopback issuer", env: oidcEnv("APP_OIDC_ISSUER", "http://127.0.0.1:9091")},
		{name: "oidc issuer query", env: oidcEnv("APP_OIDC_ISSUER", "https://auth.example.com/?x=1"), fail: true},
		{name: "oidc with disabled login", env: oidcEnv("APP_LOGIN_MODE", "disabled"), fail: true},
		{name: "oidc with reset user", env: oidcEnv("APP_PASSWORD_RESET_USER", "admin"), fail: true},
		{name: "public plaintext", env: map[string]string{"APP_PUBLIC_URL": "http://push.example.com"}, fail: true},
		{name: "missing origin", env: map[string]string{"APP_PUBLIC_URL": "/relative"}, fail: true},
		{name: "url credentials", env: map[string]string{"APP_PUBLIC_URL": "https://user:secret@example.com"}, fail: true},
		{name: "url path", env: map[string]string{"APP_PUBLIC_URL": "https://example.com/app"}, fail: true},
		{name: "url query", env: map[string]string{"APP_PUBLIC_URL": "https://example.com?"}, fail: true},
		{name: "url fragment", env: map[string]string{"APP_PUBLIC_URL": "https://example.com/#fragment"}, fail: true},
		{name: "url port", env: map[string]string{"APP_PUBLIC_URL": "https://example.com:65536"}, fail: true},
		{name: "missing port", env: map[string]string{"APP_LISTEN_ADDR": "8080"}, fail: true},
		{name: "ephemeral port", env: map[string]string{"APP_LISTEN_ADDR": ":0"}, fail: true},
		{name: "non numeric port", env: map[string]string{"APP_LISTEN_ADDR": ":http"}, fail: true},
		{name: "invalid IP", env: map[string]string{"APP_LISTEN_ADDR": "not-an-ip:8080"}, fail: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cfg, err := LoadConfig(func(key string) string { return tc.env[key] })
			if (err != nil) != tc.fail {
				t.Fatalf("config error = %v, want failure = %v", err, tc.fail)
			}
			if err == nil && !filepath.IsAbs(cfg.DataDir) {
				t.Fatal("data path must be absolute")
			}
			if err == nil && cfg.OIDC != nil && (cfg.OIDC.Issuer == "https://auth.example.com/" || strings.HasSuffix(cfg.OIDC.ClientSecret, "\n")) {
				t.Fatalf("OIDC settings not normalized: issuer %q", cfg.OIDC.Issuer)
			}
		})
	}
}

func TestStorageSurvivesRecreation(t *testing.T) {
	ctx := context.Background()
	dir := filepath.Join(t.TempDir(), "with spaces & characters")
	db, err := OpenStore(ctx, dir)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("INSERT INTO settings (key, value) VALUES ('fixture', 'retained')"); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(dir, "attachments", "fixture.txt")
	if err := os.WriteFile(file, []byte("attachment"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	db, err = OpenStore(ctx, dir)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var value string
	if err := db.QueryRow("SELECT value FROM settings WHERE key='fixture'").Scan(&value); err != nil || value != "retained" {
		t.Fatalf("stored setting = %q, error = %v", value, err)
	}
	content, err := os.ReadFile(file)
	if err != nil || string(content) != "attachment" {
		t.Fatalf("stored attachment = %q, error = %v", content, err)
	}
	if _, err := db.Exec("PRAGMA user_version=999"); err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	if newer, err := OpenStore(ctx, dir); err == nil {
		newer.Close()
		t.Fatal("newer schemas must not open")
	}
}

func TestStorageRejectsInvalidPaths(t *testing.T) {
	for _, attachmentConflict := range []bool{false, true} {
		dir := t.TempDir()
		target := dir
		if attachmentConflict {
			target = filepath.Join(dir, "attachments")
		} else {
			target = filepath.Join(dir, "file")
			dir = target
		}
		if err := os.WriteFile(target, []byte("not a directory"), 0600); err != nil {
			t.Fatal(err)
		}
		if db, err := OpenStore(context.Background(), dir); err == nil {
			db.Close()
			t.Fatal("invalid storage path must fail")
		}
	}
}

func TestHTTPFoundation(t *testing.T) {
	db, err := OpenStore(context.Background(), t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	handler := Handler(db, nil, logger, "<untrusted-build>")
	for _, tc := range []struct {
		method, path, contains string
		status                 int
	}{
		{"GET", "/", "Sign-in is disabled on this server", 200},
		{"GET", "/", "&lt;untrusted-build&gt;", 200},
		{"GET", "/style.css", "color-scheme", 200},
		{"GET", "/healthz", `{"status":"ok"}`, 200},
		{"GET", "/readyz", `{"status":"ok"}`, 200},
		{"GET", "/api/v1/items", `"code":"NOT_FOUND"`, 404},
		{"POST", "/api/v1/items", `"code":"NOT_FOUND"`, 404},
		{"GET", "/data/app.db", `"code":"NOT_FOUND"`, 404},
		{"GET", "/attachments/fixture", `"code":"NOT_FOUND"`, 404},
		{"POST", "/", `"code":"NOT_FOUND"`, 404},
	} {
		t.Run(tc.method+" "+tc.path+" "+tc.contains, func(t *testing.T) {
			w := httptest.NewRecorder()
			handler.ServeHTTP(w, httptest.NewRequest(tc.method, tc.path, nil))
			if w.Code != tc.status || !strings.Contains(w.Body.String(), tc.contains) {
				t.Fatalf("response = %d %q", w.Code, w.Body.String())
			}
			if w.Header().Get("Content-Security-Policy") == "" || w.Header().Get("Cache-Control") != "no-store" {
				t.Fatal("missing response protection")
			}
		})
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	for path, status := range map[string]int{"/healthz": 200, "/readyz": 503} {
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest(http.MethodGet, path, nil))
		if w.Code != status || strings.Contains(w.Body.String(), "database") {
			t.Fatalf("database failure: %s = %d %s", path, w.Code, w.Body.String())
		}
	}
}

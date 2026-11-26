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
		{name: "oidc unavailable", env: map[string]string{"APP_LOGIN_MODE": "oidc"}, fail: true},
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
		{"GET", "/", "Not ready for personal data", 200},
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

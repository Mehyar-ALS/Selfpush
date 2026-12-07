package app

import (
	"bytes"
	"context"
	"database/sql"
	"embed"
	"encoding/json"
	"html/template"
	"log/slog"
	"net/http"
	"time"
)

//go:embed web/*
var assets embed.FS

var statusTemplate = template.Must(template.ParseFS(assets, "web/index.html"))

// Handler serves the application. auth is nil when login is disabled.
func Handler(db *sql.DB, auth *Auth, logger *slog.Logger, version string) http.Handler {
	mux := http.NewServeMux()
	registerDeliveryTest(mux, auth, logger)
	if auth != nil {
		auth.version = version
		auth.register(mux)
	}
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
	})
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		if err := db.PingContext(ctx); err != nil {
			logger.Error("readiness check failed", "error", err)
			writeJSON(w, http.StatusServiceUnavailable, map[string]string{"status": "unavailable"})
			return
		}
		writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
	})
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		data := struct {
			Name, Version, Setup, Link string
			LoginEnabled, OIDC         bool
			User                       *User
		}{Name: DisplayName, Version: releaseName(version), LoginEnabled: auth != nil}
		if auth != nil {
			user, err := auth.currentUser(r)
			if err == nil {
				data.Link, err = auth.linkState(r.Context(), user)
			}
			if err != nil {
				logger.Error("load session", "error", err)
				http.Error(w, "Unable to load session", http.StatusInternalServerError)
				return
			}
			// Signed in, the website opens on the Pushes tab.
			if user != nil {
				http.Redirect(w, r, "/inbox", http.StatusSeeOther)
				return
			}
			data.Setup, data.OIDC = auth.setupName(), auth.mode == LoginOIDC
		}
		var body bytes.Buffer
		if err := statusTemplate.Execute(&body, data); err != nil {
			logger.Error("render status page", "error", err)
			http.Error(w, "Unable to render status page", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Write(body.Bytes())
	})
	mux.HandleFunc("GET /style.css", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/css; charset=utf-8")
		http.ServeFileFS(w, r, assets, "web/style.css")
	})
	mux.HandleFunc("GET /favicon.ico", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) { notFound(w) })
	// Rejects cross-origin unsafe requests using Sec-Fetch-Site, or Origin
	// versus Host for older browsers; SameSite=Lax cookies add depth.
	csrf := http.NewCrossOriginProtection()
	if auth != nil {
		if err := csrf.AddTrustedOrigin(auth.publicURL); err != nil {
			logger.Error("trust public origin", "error", err)
		}
	}
	protected := csrf.Handler(mux)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'self'; img-src 'self'; script-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
		// The check guards the session cookie. A request with an Authorization
		// header is authenticated by that header alone (authenticateCaller
		// never falls back to the cookie), and a web page cannot send one to
		// another origin without a CORS preflight, which this server never
		// grants. The enrollment exchange carries no credential at all. Both
		// come from clients such as the browser extension, whose origin is
		// its own.
		if r.Header.Get("Authorization") != "" || (r.Method == http.MethodPost && r.URL.Path == "/api/v1/enrollments/exchange") {
			mux.ServeHTTP(w, r)
			return
		}
		protected.ServeHTTP(w, r)
	})
}

func notFound(w http.ResponseWriter) {
	writeJSON(w, http.StatusNotFound, map[string]any{
		"error": map[string]string{"code": "NOT_FOUND", "message": "Endpoint not available"},
	})
}

func writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(body)
}

package main

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"
)

// testToken is public and shared with the Android spike; use it only with
// synthetic data on a trusted LAN.
const testToken = "selfpush-delivery-spike-test-token-not-secret"

const (
	maxRequestBytes = 4 << 10
	maxItems        = 100
	itemTTL         = time.Hour
)

type item struct {
	ID        string    `json:"id"`
	Title     string    `json:"title"`
	Body      string    `json:"body"`
	CreatedAt time.Time `json:"created_at"`
}

type createItemRequest struct {
	Title string `json:"title"`
	Body  string `json:"body"`
}

type relay struct {
	token string
	mu    sync.Mutex
	items map[string]item
}

func main() {
	defaultAddress := os.Getenv("RELAY_ADDR")
	if defaultAddress == "" {
		defaultAddress = "127.0.0.1:8787"
	}
	addressFlag := flag.String("addr", defaultAddress, "listen address, for example 0.0.0.0:8787 for LAN tests")
	flag.Parse()
	address := *addressFlag

	token := os.Getenv("RELAY_TOKEN")
	if token == "" {
		token = testToken
		log.Printf("RELAY_TOKEN not set; using the public test token %q (synthetic data on a trusted LAN only)", testToken)
	}
	if len(token) < 32 {
		log.Fatal("RELAY_TOKEN must contain at least 32 characters")
	}
	if _, _, err := net.SplitHostPort(address); err != nil {
		log.Fatalf("invalid RELAY_ADDR: %v", err)
	}

	r := &relay{token: token, items: make(map[string]item)}
	server := &http.Server{
		Addr:              address,
		Handler:           r.routes(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      10 * time.Second,
		IdleTimeout:       30 * time.Second,
	}

	stopped := make(chan os.Signal, 1)
	signal.Notify(stopped, os.Interrupt, syscall.SIGTERM)
	defer signal.Stop(stopped)
	go func() {
		<-stopped
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := server.Shutdown(ctx); err != nil {
			log.Printf("shutdown failed: %v", err)
		}
	}()

	log.Printf("delivery test relay listening on %s", address)
	if err := server.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}

func (r *relay) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
	})
	mux.Handle("POST /v1/items", r.authorize(http.HandlerFunc(r.createItem)))
	mux.Handle("GET /v1/items/{id}", r.authorize(http.HandlerFunc(r.getItem)))
	return http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		mux.ServeHTTP(w, req)
	})
}

func (r *relay) authorize(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		const prefix = "Bearer "
		value := req.Header.Get("Authorization")
		if !strings.HasPrefix(value, prefix) ||
			subtle.ConstantTimeCompare([]byte(strings.TrimPrefix(value, prefix)), []byte(r.token)) != 1 {
			writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "unauthorized"})
			return
		}
		next.ServeHTTP(w, req)
	})
}

func (r *relay) createItem(w http.ResponseWriter, req *http.Request) {
	req.Body = http.MaxBytesReader(w, req.Body, maxRequestBytes)
	decoder := json.NewDecoder(req.Body)
	decoder.DisallowUnknownFields()
	var input createItemRequest
	if err := decoder.Decode(&input); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid item"})
		return
	}
	if input.Title == "" || len(input.Title) > 160 || len(input.Body) > 4_000 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid item"})
		return
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid item"})
		return
	}

	bytes := make([]byte, 16)
	if _, err := rand.Read(bytes); err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "item creation failed"})
		return
	}
	created := item{
		ID:        base64.RawURLEncoding.EncodeToString(bytes),
		Title:     input.Title,
		Body:      input.Body,
		CreatedAt: time.Now().UTC(),
	}

	r.mu.Lock()
	r.pruneLocked(time.Now())
	if len(r.items) >= maxItems {
		r.removeOldestLocked()
	}
	r.items[created.ID] = created
	r.mu.Unlock()

	writeJSON(w, http.StatusCreated, created)
}

func (r *relay) getItem(w http.ResponseWriter, req *http.Request) {
	id := req.PathValue("id")
	r.mu.Lock()
	r.pruneLocked(time.Now())
	found, ok := r.items[id]
	r.mu.Unlock()
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "not found"})
		return
	}
	writeJSON(w, http.StatusOK, found)
}

func (r *relay) pruneLocked(now time.Time) {
	for id, found := range r.items {
		if now.Sub(found.CreatedAt) >= itemTTL {
			delete(r.items, id)
		}
	}
}

func (r *relay) removeOldestLocked() {
	var oldestID string
	var oldest time.Time
	for id, found := range r.items {
		if oldestID == "" || found.CreatedAt.Before(oldest) {
			oldestID = id
			oldest = found.CreatedAt
		}
	}
	delete(r.items, oldestID)
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(value); err != nil {
		fmt.Fprintln(os.Stderr, "write JSON response failed")
	}
}

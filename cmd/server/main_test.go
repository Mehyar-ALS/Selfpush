package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestHealthcheck(t *testing.T) {
	var status atomic.Int32
	status.Store(http.StatusOK)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/readyz" {
			t.Errorf("healthcheck requested %s", r.URL.Path)
		}
		w.WriteHeader(int(status.Load()))
	}))
	defer server.Close()
	t.Setenv("APP_LISTEN_ADDR", strings.TrimPrefix(server.URL, "http://"))
	// Health checks must not depend on production-only public URL or login configuration.
	t.Setenv("APP_PUBLIC_URL", "invalid")
	t.Setenv("HTTP_PROXY", "http://127.0.0.1:1")
	if err := healthcheck(); err != nil {
		t.Fatal(err)
	}
	status.Store(http.StatusServiceUnavailable)
	if err := healthcheck(); err == nil {
		t.Fatal("unhealthy server must fail the probe")
	}
	server.Close()
	if err := healthcheck(); err == nil {
		t.Fatal("stopped server must fail the probe")
	}
	t.Setenv("APP_LISTEN_ADDR", "invalid")
	if err := healthcheck(); err == nil {
		t.Fatal("invalid probe address must fail")
	}
}

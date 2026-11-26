package app

import (
	"encoding/base64"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestDeliveryTestFixture(t *testing.T) {
	if id, err := base64.RawURLEncoding.DecodeString(deliveryTestItemID); err != nil || len(id) != 16 {
		t.Fatalf("fixture ID is not a valid spike item ID: %v", err)
	}
	handler := Handler(nil, nil, slog.New(slog.NewTextHandler(io.Discard, nil)), "test")

	for _, tc := range []struct {
		name, method, path, token string
		status                    int
	}{
		{"missing token", "GET", "/v1/items/" + deliveryTestItemID, "", http.StatusUnauthorized},
		{"wrong token", "GET", "/v1/items/" + deliveryTestItemID, "incorrect", http.StatusUnauthorized},
		{"unknown item", "GET", "/v1/items/unknown", deliveryTestToken, http.StatusNotFound},
		{"no item creation", "POST", "/v1/items", deliveryTestToken, http.StatusNotFound},
	} {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(tc.method, tc.path, nil)
			if tc.token != "" {
				req.Header.Set("Authorization", "Bearer "+tc.token)
			}
			recorder := httptest.NewRecorder()
			handler.ServeHTTP(recorder, req)
			if recorder.Code != tc.status {
				t.Fatalf("status = %d, want %d", recorder.Code, tc.status)
			}
		})
	}

	req := httptest.NewRequest(http.MethodGet, "/v1/items/"+deliveryTestItemID, nil)
	req.Header.Set("Authorization", "Bearer "+deliveryTestToken)
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, req)
	if recorder.Code != http.StatusOK {
		t.Fatalf("fixture status = %d, body = %s", recorder.Code, recorder.Body.String())
	}
	var item struct {
		ID    string `json:"id"`
		Title string `json:"title"`
		Body  string `json:"body"`
	}
	if err := json.Unmarshal(recorder.Body.Bytes(), &item); err != nil {
		t.Fatal(err)
	}
	if item.ID != deliveryTestItemID || item.Title != "Delivery check" || item.Body != "Synthetic item fetched after wake" {
		t.Fatalf("unexpected fixture: %+v", item)
	}
}

func TestDeliveryTestPage(t *testing.T) {
	handler := Handler(nil, nil, slog.New(slog.NewTextHandler(io.Discard, nil)), "test")
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, httptest.NewRequest(http.MethodGet, "/delivery-test", nil))
	if recorder.Code != http.StatusOK || !strings.Contains(recorder.Body.String(), `data-item-id="`+deliveryTestItemID+`"`) {
		t.Fatalf("page = %d %q", recorder.Code, recorder.Body.String())
	}
	policy := recorder.Header().Get("Content-Security-Policy")
	if !strings.Contains(policy, "script-src 'self'") || !strings.Contains(policy, "connect-src https:") || !strings.Contains(policy, "form-action 'none'") {
		t.Fatalf("unexpected delivery test content security policy: %s", policy)
	}
	home := httptest.NewRecorder()
	handler.ServeHTTP(home, httptest.NewRequest(http.MethodGet, "/", nil))
	if strings.Contains(home.Header().Get("Content-Security-Policy"), "connect-src https:") {
		t.Fatal("delivery test network permission must not apply to the home page")
	}

	script := httptest.NewRecorder()
	handler.ServeHTTP(script, httptest.NewRequest(http.MethodGet, "/delivery-test.js", nil))
	if script.Code != http.StatusOK || !strings.HasPrefix(script.Header().Get("Content-Type"), "text/javascript") {
		t.Fatalf("script = %d, content type = %q", script.Code, script.Header().Get("Content-Type"))
	}
}

package app

import (
	"net/http"
	"testing"
)

// The browser extension calls the API from its own moz-extension:// origin,
// so its requests look cross-site to the server.
func TestExtensionOriginRequests(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	ext := []string{"Origin", "moz-extension://0d7c3f5e-1111-4222-8333-944455556666", "Sec-Fetch-Site", "cross-site"}

	w := f.api("POST", "/api/v1/enrollments/exchange", map[string]string{"key": f.newKey(session).Key, "name": "Firefox"}, "", "", ext...)
	if w.Code != http.StatusCreated {
		t.Fatalf("exchange from the extension = %d %s", w.Code, w.Body)
	}
	device := decode[exchangeResponse](t, w)

	push := map[string]any{"type": "link", "title": "Example", "url": "https://example.com/", "all_devices": true}
	w = f.api("POST", "/api/v1/pushes", push, "", device.Token, append(ext, "Idempotency-Key", "ext-1")...)
	if w.Code != http.StatusCreated {
		t.Fatalf("send from the extension = %d %s", w.Code, w.Body)
	}
	if w := f.api("GET", "/api/v1/devices", nil, "", device.Token, ext...); w.Code != http.StatusOK {
		t.Fatalf("list devices from the extension = %d", w.Code)
	}

	// The cookie stays protected: a cross-site request that relies on it is refused.
	w = f.api("POST", "/api/v1/pushes", push, session, "", append(ext, "Idempotency-Key", "ext-2")...)
	if w.Code != http.StatusForbidden {
		t.Fatalf("cross-site send with the session cookie = %d, want 403", w.Code)
	}
	if w := f.api("POST", "/api/v1/enrollments", nil, session, "", ext...); w.Code != http.StatusForbidden {
		t.Fatalf("cross-site key creation with the session cookie = %d, want 403", w.Code)
	}
}

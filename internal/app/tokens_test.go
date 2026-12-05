package app

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"strings"
	"testing"
)

var tokenPattern = regexp.MustCompile(`spa_[A-Z0-9]+`)

// createToken makes an automation token on the devices page and returns its secret.
func (f *authFixture) createToken(session, name string) string {
	f.t.Helper()
	w := f.post("/devices/tokens", session, url.Values{"name": {name}})
	if w.Code != http.StatusOK {
		f.t.Fatalf("create token = %d %s", w.Code, w.Body)
	}
	secret := tokenPattern.FindString(w.Body.String())
	if secret == "" {
		f.t.Fatal("the new token is not shown")
	}
	return secret
}

func TestAutomationTokenSendsButCannotRead(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone")
	secret := f.createToken(alice, "Backup script")

	note := map[string]any{"type": "note", "title": "Backup", "body": "Finished", "all_devices": true}
	w := f.api("POST", "/api/v1/pushes", note, "", secret, "Idempotency-Key", "k1")
	if w.Code != http.StatusCreated {
		t.Fatalf("send = %d %s", w.Code, w.Body)
	}
	sent := decode[pushJSON](t, w)
	if sent.Sender != (senderJSON{Kind: "automation", Name: "Backup script"}) || len(sent.Recipients) != 1 {
		t.Fatalf("sender = %+v, recipients = %d", sent.Sender, len(sent.Recipients))
	}
	link := map[string]any{"type": "link", "url": "https://example.com/", "device_ids": []string{phone.Device.ID}}
	if w := f.api("POST", "/api/v1/pushes", link, "", secret, "Idempotency-Key", "k2"); w.Code != http.StatusCreated {
		t.Fatalf("link = %d %s", w.Code, w.Body)
	}

	for _, r := range []struct{ method, path string }{
		{"GET", "/api/v1/pushes"},
		{"GET", "/api/v1/pushes/" + sent.ID},
		{"GET", "/api/v1/events"},
		{"GET", "/api/v1/devices"},
		{"GET", "/api/v1/me"},
		{"GET", "/api/v1/crypto/roster"},
		{"GET", "/api/v1/crypto/envelopes"},
		{"POST", "/api/v1/uploads"},
		{"PUT", "/api/v1/devices/" + phone.Device.ID + "/color"},
		{"DELETE", "/api/v1/devices/" + phone.Device.ID},
	} {
		if w := f.api(r.method, r.path, map[string]string{}, "", secret); w.Code != http.StatusForbidden || errorCode(t, w) != "TOKEN_SCOPE" {
			t.Fatalf("%s %s = %d %s", r.method, r.path, w.Code, w.Body)
		}
	}
	file := map[string]any{"type": "file", "upload_id": "X", "all_devices": true}
	if w := f.api("POST", "/api/v1/pushes", file, "", secret, "Idempotency-Key", "k3"); w.Code != http.StatusForbidden || errorCode(t, w) != "TOKEN_SCOPE" {
		t.Fatalf("file = %d %s", w.Code, w.Body)
	}

	// The phone sees who sent it.
	got := decode[pushJSON](t, f.api("GET", "/api/v1/pushes/"+sent.ID, nil, "", phone.Token))
	if got.Sender.Name != "Backup script" || got.Sender.Kind != "automation" {
		t.Fatalf("phone sees sender %+v", got.Sender)
	}
	if !strings.Contains(f.do("GET", "/inbox", nil, alice).Body.String(), "Backup script (automation)") {
		t.Fatal("the inbox page does not name the token")
	}
}

func TestAutomationTokenLifecycle(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice, bob := f.signIn("alice"), f.signIn("bob")
	f.enroll(alice, "Phone")
	secret := f.createToken(alice, "Backup script")
	send := func(key string) *httptest.ResponseRecorder {
		note := map[string]any{"type": "note", "body": "hi", "all_devices": true}
		return f.api("POST", "/api/v1/pushes", note, "", secret, "Idempotency-Key", key)
	}

	page := f.do("GET", "/devices", nil, alice).Body.String()
	if !strings.Contains(page, "Backup script") || strings.Contains(page, secret) {
		t.Fatal("the devices page must list the token without its secret")
	}
	var id string
	if err := f.auth.db.QueryRow("SELECT id FROM automation_tokens").Scan(&id); err != nil {
		t.Fatal(err)
	}
	var stored int
	if err := f.auth.db.QueryRow("SELECT count(*) FROM automation_tokens WHERE token_hash = ?", []byte(secret)).Scan(&stored); err != nil || stored != 0 {
		t.Fatal("the secret must be stored hashed")
	}

	if w := f.post("/devices/tokens", alice, url.Values{"name": {" ‮ "}}); w.Code != http.StatusBadRequest {
		t.Fatalf("blank name = %d", w.Code)
	}
	if w := f.post("/devices/tokens/"+id+"/revoke", bob, nil); w.Code != http.StatusNotFound {
		t.Fatalf("another user's revoke = %d", w.Code)
	}
	if w := send("k1"); w.Code != http.StatusCreated {
		t.Fatalf("send = %d %s", w.Code, w.Body)
	}

	if w := f.post("/devices/tokens/"+id+"/revoke", alice, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("revoke = %d", w.Code)
	}
	if w := send("k2"); w.Code != http.StatusUnauthorized || errorCode(t, w) != "UNAUTHENTICATED" {
		t.Fatalf("after revoke = %d %s", w.Code, w.Body)
	}
	if !strings.Contains(f.do("GET", "/inbox", nil, alice).Body.String(), "Backup script (automation)") {
		t.Fatal("a push keeps its sender after the token is revoked")
	}
	if w := f.api("POST", "/api/v1/pushes", map[string]any{"type": "note", "body": "x", "all_devices": true}, "", "spa_UNKNOWN",
		"Idempotency-Key", "k3"); w.Code != http.StatusUnauthorized {
		t.Fatalf("unknown token = %d", w.Code)
	}

	for i := range maxAutomationTokens {
		f.createToken(alice, "Script "+string(rune('A'+i)))
	}
	if w := f.post("/devices/tokens", alice, url.Values{"name": {"One more"}}); w.Code != http.StatusConflict {
		t.Fatalf("over the limit = %d", w.Code)
	}
}

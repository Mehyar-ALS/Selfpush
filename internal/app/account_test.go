package app

import (
	"net/http"
	"net/url"
	"strings"
	"testing"
)

func TestChangePassword(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	f.createUser("mehyar", "old password")
	_, here := f.login("mehyar", "old password", "")
	_, elsewhere := f.login("mehyar", "old password", "")
	if here == "" || elsewhere == "" {
		t.Fatal("login failed")
	}

	page := f.do("GET", "/account", nil, here)
	if page.Code != http.StatusOK || !strings.Contains(page.Body.String(), `action="/account/password"`) ||
		!strings.Contains(page.Body.String(), `autocomplete="current-password"`) {
		t.Fatalf("account page = %d %s", page.Code, page.Body)
	}
	if w := f.do("GET", "/account", nil, ""); w.Code != http.StatusSeeOther {
		t.Fatalf("signed-out account page = %d", w.Code)
	}

	change := func(current, next, confirm string) *http.Response {
		return f.do("POST", "/account/password", url.Values{"current": {current}, "password": {next}, "confirm": {confirm}}, here).Result()
	}
	for name, c := range map[string][3]string{
		"wrong current": {"not it", "new password", "new password"},
		"too short":     {"old password", "short77", "short77"},
		"mismatch":      {"old password", "new password", "new passw0rd"},
		"unchanged":     {"old password", "old password", "old password"},
	} {
		if res := change(c[0], c[1], c[2]); res.StatusCode != http.StatusBadRequest {
			t.Errorf("%s = %d", name, res.StatusCode)
		}
	}
	if w, _ := f.login("mehyar", "old password", ""); f.sessionCookie(w) == nil {
		t.Fatal("a refused change altered the password")
	}

	res := change("old password", "new password", "new password")
	if res.StatusCode != http.StatusSeeOther || res.Header.Get("Location") != "/account?changed=1" {
		t.Fatalf("change = %d %s", res.StatusCode, res.Header.Get("Location"))
	}
	if f.me(here) != http.StatusOK {
		t.Fatal("the session that changed the password was signed out")
	}
	if f.me(elsewhere) != http.StatusUnauthorized {
		t.Fatal("another session survived the change")
	}
	if w, _ := f.login("mehyar", "old password", ""); f.sessionCookie(w) != nil {
		t.Fatal("the old password still works")
	}
	if w, _ := f.login("mehyar", "new password", ""); f.sessionCookie(w) == nil {
		t.Fatal("the new password does not work")
	}
	var audited int
	if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM audit_log WHERE action = 'account.password.change' AND target_id = 'mehyar-id'").Scan(&audited); err != nil || audited != 1 {
		t.Fatalf("audit entries = %d %v", audited, err)
	}
	if !strings.Contains(f.do("GET", "/account?changed=1", nil, here).Body.String(), "Password changed") {
		t.Fatal("no confirmation after the change")
	}
}

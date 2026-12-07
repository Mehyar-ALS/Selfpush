package app

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

var testArgonParams = argonParams{Memory: 64, Time: 1, Threads: 1}

type authFixture struct {
	t       *testing.T
	db      dbCloser
	auth    *Auth
	handler http.Handler
	logs    *bytes.Buffer
	clock   time.Time
}

type dbCloser interface{ Close() error }

func newAuthFixture(t *testing.T, dir, resetUser string) (*authFixture, error) {
	t.Helper()
	return newConfigFixture(t, dir, Config{PublicURL: "https://push.example.com", LoginMode: LoginLocal, PasswordResetUser: resetUser})
}

func newConfigFixture(t *testing.T, dir string, cfg Config) (*authFixture, error) {
	t.Helper()
	if cfg.DataDir == "" {
		cfg.DataDir = dir
	}
	db, err := OpenStore(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	f := &authFixture{t: t, db: db, logs: &bytes.Buffer{}, clock: time.Unix(1_800_000_000, 0)}
	logger := slog.New(slog.NewJSONHandler(f.logs, nil))
	f.auth, err = newAuth(context.Background(), db, cfg, logger, testArgonParams)
	if err != nil {
		return nil, err
	}
	f.auth.now = func() time.Time { return f.clock }
	f.handler = Handler(db, f.auth, logger, "test")
	return f, nil
}

func (f *authFixture) setupCode() string {
	f.t.Helper()
	scanner := bufio.NewScanner(bytes.NewReader(f.logs.Bytes()))
	code := ""
	for scanner.Scan() {
		var entry map[string]any
		if json.Unmarshal(scanner.Bytes(), &entry) == nil {
			if c, ok := entry["setup_code"].(string); ok {
				code = c
			}
		}
	}
	return code
}

func (f *authFixture) createUser(username, password string) {
	f.t.Helper()
	_, err := f.auth.db.Exec("INSERT INTO users (id, username, password_hash, is_admin, created_at, updated_at) VALUES (?, ?, ?, 1, 0, 0)",
		username+"-id", username, hashPassword(testArgonParams, password))
	if err != nil {
		f.t.Fatal(err)
	}
}

func (f *authFixture) do(method, path string, form url.Values, token string, headers ...string) *httptest.ResponseRecorder {
	f.t.Helper()
	var body *strings.Reader
	if form != nil {
		body = strings.NewReader(form.Encode())
	} else {
		body = strings.NewReader("")
	}
	req := httptest.NewRequest(method, path, body)
	if form != nil {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	for i := 0; i+1 < len(headers); i += 2 {
		req.Header.Set(headers[i], headers[i+1])
	}
	if token != "" {
		req.AddCookie(&http.Cookie{Name: f.auth.cookieName, Value: token})
	}
	w := httptest.NewRecorder()
	f.handler.ServeHTTP(w, req)
	return w
}

func (f *authFixture) sessionCookie(w *httptest.ResponseRecorder) *http.Cookie {
	for _, c := range w.Result().Cookies() {
		if c.Name == f.auth.cookieName {
			return c
		}
	}
	return nil
}

func (f *authFixture) login(username, password, token string) (*httptest.ResponseRecorder, string) {
	f.t.Helper()
	w := f.do("POST", "/login", url.Values{"username": {username}, "password": {password}}, token)
	if c := f.sessionCookie(w); c != nil {
		return w, c.Value
	}
	return w, ""
}

func (f *authFixture) me(token string) int {
	f.t.Helper()
	return f.do("GET", "/api/v1/me", nil, token).Code
}

func mustFixture(t *testing.T, dir, resetUser string) *authFixture {
	t.Helper()
	f, err := newAuthFixture(t, dir, resetUser)
	if err != nil {
		t.Fatal(err)
	}
	return f
}

const (
	goodPassword  = "correct horse battery staple"
	otherPassword = "another long enough passphrase"
)

func TestBootstrapSetup(t *testing.T) {
	dir := t.TempDir()
	f := mustFixture(t, dir, "")
	code := f.setupCode()
	if len(code) != 39 {
		t.Fatalf("setup code %q was not logged", code)
	}
	if w := f.do("GET", "/setup", nil, ""); w.Code != 200 || !strings.Contains(w.Body.String(), "Create administrator") {
		t.Fatalf("setup page = %d", w.Code)
	}
	if w := f.do("GET", "/", nil, ""); !strings.Contains(w.Body.String(), `href="/setup"`) {
		t.Fatal("home page must point to pending setup")
	}
	form := func(code, username, password string) url.Values {
		return url.Values{"code": {code}, "username": {username}, "password": {password}, "confirm": {password}}
	}
	for name, tc := range map[string]struct {
		form   url.Values
		status int
	}{
		"wrong code":       {form("AAAA-BBBB", "admin", goodPassword), http.StatusUnauthorized},
		"short password":   {form(code, "admin", "short77"), http.StatusBadRequest},
		"invalid username": {form(code, "bad name", goodPassword), http.StatusBadRequest},
		"mismatch":         {url.Values{"code": {code}, "username": {"admin"}, "password": {goodPassword}, "confirm": {otherPassword}}, http.StatusBadRequest},
	} {
		if w := f.do("POST", "/setup", tc.form, ""); w.Code != tc.status || f.sessionCookie(w) != nil {
			t.Fatalf("%s: status = %d, want %d", name, w.Code, tc.status)
		}
	}
	// Codes are accepted without separators and in lowercase.
	loose := strings.ToLower(strings.ReplaceAll(code, "-", " "))
	w := f.do("POST", "/setup", form(loose, " Admin ", goodPassword), "")
	cookie := f.sessionCookie(w)
	if w.Code != http.StatusSeeOther || cookie == nil {
		t.Fatalf("setup = %d %s", w.Code, w.Body.String())
	}
	if cookie.Name != "__Host-selfpush_session" || !cookie.Secure || !cookie.HttpOnly ||
		cookie.SameSite != http.SameSiteLaxMode || cookie.Path != "/" || cookie.Domain != "" {
		t.Fatalf("unprotected session cookie: %+v", cookie)
	}
	me := f.do("GET", "/api/v1/me", nil, cookie.Value)
	if me.Code != 200 || me.Body.String() != "{\"is_admin\":true,\"username\":\"admin\"}\n" {
		t.Fatalf("me = %d %s", me.Code, me.Body.String())
	}
	if w := f.do("POST", "/setup", form(code, "second", goodPassword), ""); w.Code != http.StatusNotFound {
		t.Fatalf("reused setup code = %d", w.Code)
	}
	if w := f.do("GET", "/setup", nil, ""); w.Code != http.StatusNotFound {
		t.Fatalf("completed setup page = %d", w.Code)
	}
	for _, path := range []string{"/register", "/signup", "/api/v1/users", "/api/v1/register"} {
		if w := f.do("POST", path, url.Values{"username": {"x"}, "password": {goodPassword}}, ""); w.Code != http.StatusNotFound {
			t.Fatalf("registration route %s = %d", path, w.Code)
		}
	}

	restarted := mustFixture(t, dir, "")
	if restarted.setupCode() != "" || restarted.do("GET", "/setup", nil, "").Code != http.StatusNotFound {
		t.Fatal("setup must not reopen once an account exists")
	}
	if restarted.me(cookie.Value) != 200 {
		t.Fatal("sessions must survive restart")
	}
}

func TestBootstrapRejectsExistingAccount(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	code := f.setupCode()
	// An account created out of band after startup must close setup.
	f.createUser("existing", goodPassword)
	form := url.Values{"code": {code}, "username": {"admin"}, "password": {goodPassword}, "confirm": {goodPassword}}
	if w := f.do("POST", "/setup", form, ""); w.Code != http.StatusNotFound || f.sessionCookie(w) != nil {
		t.Fatalf("setup with existing account = %d", w.Code)
	}
	var admins int
	f.auth.db.QueryRow("SELECT COUNT(*) FROM users WHERE username = 'admin'").Scan(&admins)
	if admins != 0 {
		t.Fatal("setup created a second administrator")
	}
}

func TestLoginSessions(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	f.createUser("admin", goodPassword)
	if f.me("") != http.StatusUnauthorized || f.me("forged") != http.StatusUnauthorized {
		t.Fatal("anonymous request must be rejected")
	}
	for _, creds := range [][2]string{{"admin", otherPassword}, {"nobody", goodPassword}} {
		w, token := f.login(creds[0], creds[1], "")
		if w.Code != http.StatusUnauthorized || token != "" || !strings.Contains(w.Body.String(), "Incorrect username or password.") {
			t.Fatalf("invalid login %v = %d", creds, w.Code)
		}
	}
	w, first := f.login("ADMIN", goodPassword, "")
	if w.Code != http.StatusSeeOther || first == "" || f.me(first) != 200 {
		t.Fatalf("login = %d", w.Code)
	}
	if w := f.do("GET", "/login", nil, first); w.Code != http.StatusSeeOther {
		t.Fatalf("signed-in login page = %d", w.Code)
	}
	if w := f.do("GET", "/", nil, first); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/inbox" {
		t.Fatalf("signed-in home page = %d, want the Pushes tab", w.Code)
	}
	if w := f.do("GET", "/inbox", nil, first); !strings.Contains(w.Body.String(), `href="/account" aria-label="Account: admin">admin</a>`) {
		t.Fatal("the top bar must show the signed-in account")
	}

	_, second := f.login("admin", goodPassword, first)
	if second == "" || second == first || f.me(first) != http.StatusUnauthorized || f.me(second) != 200 {
		t.Fatal("login must rotate the presented session")
	}
	w = f.do("POST", "/logout", nil, second)
	if c := f.sessionCookie(w); w.Code != http.StatusSeeOther || c == nil || c.MaxAge >= 0 {
		t.Fatalf("logout = %d", w.Code)
	}
	if f.me(second) != http.StatusUnauthorized {
		t.Fatal("logout must end the session")
	}

	_, idle := f.login("admin", goodPassword, "")
	f.clock = f.clock.Add(sessionIdleTimeout + time.Second)
	if f.me(idle) != http.StatusUnauthorized {
		t.Fatal("idle session must expire")
	}
	_, active := f.login("admin", goodPassword, "")
	for range 4 {
		f.clock = f.clock.Add(6 * 24 * time.Hour)
		if f.me(active) != 200 {
			t.Fatal("activity must extend the idle timeout")
		}
	}
	f.clock = f.clock.Add(6 * 24 * time.Hour)
	if f.me(active) != http.StatusUnauthorized {
		t.Fatal("session must expire at the absolute timeout")
	}
}

func TestLoginRateLimit(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	f.createUser("admin", goodPassword)
	for range 5 {
		if w, _ := f.login("admin", otherPassword, ""); w.Code != http.StatusUnauthorized {
			t.Fatalf("failed attempt = %d", w.Code)
		}
	}
	w, token := f.login("admin", goodPassword, "")
	if w.Code != http.StatusTooManyRequests || token != "" || w.Header().Get("Retry-After") == "" {
		t.Fatalf("limited attempt = %d", w.Code)
	}
	f.clock = f.clock.Add(time.Minute)
	if w, token := f.login("admin", goodPassword, ""); w.Code != http.StatusSeeOther || token == "" {
		t.Fatalf("attempt after wait = %d", w.Code)
	}
	// Spraying many usernames from one address hits the address limit.
	limited := false
	for i := range 25 {
		if w, _ := f.login("user"+string(rune('a'+i)), otherPassword, ""); w.Code == http.StatusTooManyRequests {
			limited = true
			break
		}
	}
	if !limited {
		t.Fatal("per-address limit was not applied")
	}
}

func TestCrossOriginRequestsRejected(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	f.createUser("admin", goodPassword)
	_, token := f.login("admin", goodPassword, "")
	creds := url.Values{"username": {"admin"}, "password": {goodPassword}}
	for name, headers := range map[string][]string{
		"cross-site fetch metadata": {"Sec-Fetch-Site", "cross-site"},
		"same-site fetch metadata":  {"Sec-Fetch-Site", "same-site"},
		"foreign origin":            {"Origin", "https://attacker.example"},
	} {
		if w := f.do("POST", "/login", creds, "", headers...); w.Code != http.StatusForbidden || f.sessionCookie(w) != nil {
			t.Fatalf("%s login = %d", name, w.Code)
		}
		if w := f.do("POST", "/logout", nil, token, headers...); w.Code != http.StatusForbidden {
			t.Fatalf("%s logout = %d", name, w.Code)
		}
	}
	if f.me(token) != 200 {
		t.Fatal("rejected cross-origin logout must not end the session")
	}
	// A proxy may rewrite Host; the configured public origin stays trusted.
	if w := f.do("POST", "/login", creds, "", "Origin", "https://push.example.com"); w.Code != http.StatusSeeOther {
		t.Fatalf("public origin login = %d", w.Code)
	}
	if w := f.do("POST", "/login", creds, "", "Sec-Fetch-Site", "same-origin"); w.Code != http.StatusSeeOther {
		t.Fatalf("same-origin login = %d", w.Code)
	}
	if policy := f.do("GET", "/login", nil, "").Header().Get("Content-Security-Policy"); !strings.Contains(policy, "form-action 'self'") {
		t.Fatalf("login form policy = %s", policy)
	}
}

func TestPasswordReset(t *testing.T) {
	dir := t.TempDir()
	f := mustFixture(t, dir, "")
	if f.setupCode() == "" {
		t.Fatal("bootstrap code missing")
	}
	f.createUser("admin", goodPassword)
	_, oldSession := f.login("admin", goodPassword, "")

	if _, err := newAuthFixture(t, dir, "nobody"); err == nil || !strings.Contains(err.Error(), "does not exist") {
		t.Fatalf("reset for missing account: %v", err)
	}
	r := mustFixture(t, dir, "admin")
	code := r.setupCode()
	if code == "" {
		t.Fatal("reset code was not logged")
	}
	if w := r.do("GET", "/login", nil, ""); !strings.Contains(w.Body.String(), "A password reset is pending") {
		t.Fatal("login page must mention the pending reset")
	}
	if w := r.do("GET", "/setup", nil, ""); !strings.Contains(w.Body.String(), `value="admin"`) {
		t.Fatal("reset page must name the account")
	}
	// The submitted username is ignored; only the configured account is reset.
	form := url.Values{"code": {code}, "username": {"other"}, "password": {otherPassword}, "confirm": {otherPassword}}
	w := r.do("POST", "/setup", form, "")
	if w.Code != http.StatusSeeOther || r.sessionCookie(w) == nil {
		t.Fatalf("reset = %d %s", w.Code, w.Body.String())
	}
	if r.me(oldSession) != http.StatusUnauthorized || r.me(r.sessionCookie(w).Value) != 200 {
		t.Fatal("reset must revoke old sessions and sign in")
	}
	if w, _ := r.login("admin", goodPassword, ""); w.Code != http.StatusUnauthorized {
		t.Fatal("old password must stop working")
	}
	if w, _ := r.login("admin", otherPassword, ""); w.Code != http.StatusSeeOther {
		t.Fatal("new password must work")
	}
	if w := r.do("POST", "/setup", form, ""); w.Code != http.StatusNotFound {
		t.Fatalf("reused reset code = %d", w.Code)
	}
}

func TestLoginDisabled(t *testing.T) {
	db, err := OpenStore(context.Background(), t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	handler := Handler(db, nil, slog.New(slog.DiscardHandler), "test")
	for _, path := range []string{"/login", "/setup", "/api/v1/me"} {
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest("GET", path, nil))
		if w.Code != http.StatusNotFound {
			t.Fatalf("%s = %d in disabled mode", path, w.Code)
		}
	}
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, httptest.NewRequest("GET", "/", nil))
	if !strings.Contains(w.Body.String(), "Sign-in is disabled") {
		t.Fatal("home page must state that sign-in is disabled")
	}
}

func TestPasswordHashing(t *testing.T) {
	encoded := hashPassword(defaultArgonParams, goodPassword)
	if !strings.HasPrefix(encoded, "$argon2id$v=19$m=65536,t=3,p=4$") {
		t.Fatalf("hash = %s", encoded)
	}
	if ok, err := checkPassword(encoded, goodPassword); !ok || err != nil {
		t.Fatalf("correct password: %v %v", ok, err)
	}
	if ok, err := checkPassword(encoded, otherPassword); ok || err != nil {
		t.Fatalf("wrong password: %v %v", ok, err)
	}
	if hashPassword(testArgonParams, goodPassword) == hashPassword(testArgonParams, goodPassword) {
		t.Fatal("hashes must be salted")
	}
	for _, bad := range []string{"", "plain", "$argon2i$v=19$m=64,t=1,p=1$c2FsdHNhbHQ$a2V5a2V5a2V5a2V5a2V5", "$argon2id$v=19$m=99999999,t=1,p=1$c2FsdHNhbHQ$a2V5a2V5a2V5a2V5a2V5"} {
		if _, err := checkPassword(bad, goodPassword); err == nil {
			t.Fatalf("malformed hash accepted: %q", bad)
		}
	}
}

func TestMigrationPreservesSettings(t *testing.T) {
	dir := t.TempDir()
	db, err := OpenStore(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	// Recreate a version 1 database as released before accounts existed.
	if _, err := db.Exec(`DROP TABLE audit_log; DROP TABLE invites; DROP TABLE events; DROP TABLE idempotency_keys; DROP TABLE push_recipients; DROP TABLE pushes; DROP TABLE uploads; DROP TABLE envelopes; DROP TABLE envelope_sends; DROP TABLE pairing_messages; DROP TABLE device_vouches; DROP TABLE device_crypto_keys; DROP TABLE automation_tokens;
		DROP TABLE identities; DROP TABLE enrollments; DROP TABLE devices; DROP TABLE sessions; DROP TABLE users; PRAGMA user_version=1;
		INSERT INTO settings (key, value) VALUES ('fixture', 'retained')`); err != nil {
		t.Fatal(err)
	}
	db.Close()
	db, err = OpenStore(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var version, users int
	var value string
	if err := db.QueryRow("PRAGMA user_version").Scan(&version); err != nil || version != schemaVersion {
		t.Fatalf("version = %d, %v", version, err)
	}
	if err := db.QueryRow("SELECT value FROM settings WHERE key = 'fixture'").Scan(&value); err != nil || value != "retained" {
		t.Fatalf("setting = %q, %v", value, err)
	}
	if err := db.QueryRow("SELECT COUNT(*) FROM users").Scan(&users); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow("SELECT COUNT(*) FROM devices JOIN enrollments ON enrollments.device_id = devices.id").Scan(&users); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(`SELECT COUNT(*) FROM pushes JOIN push_recipients ON push_recipients.push_id = pushes.id
		JOIN devices ON devices.id = push_recipients.device_id WHERE devices.push_endpoint IS NOT NULL`).Scan(&users); err != nil {
		t.Fatal(err)
	}
}

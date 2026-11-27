package app

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"
)

const deliveryItemPath = "/v1/items/" + deliveryTestItemID

type enrollmentResponse struct {
	ID            string    `json:"id"`
	Key           string    `json:"key"`
	Server        string    `json:"server"`
	EnrollmentURI string    `json:"enrollment_uri"`
	ExpiresAt     time.Time `json:"expires_at"`
}

type exchangeResponse struct {
	Device    deviceJSON `json:"device"`
	Username  string     `json:"username"`
	Token     string     `json:"token"`
	TokenType string     `json:"token_type"`
}

// api sends a JSON request with an optional session cookie or bearer token.
func (f *authFixture) api(method, path string, body any, session, bearer string, headers ...string) *httptest.ResponseRecorder {
	f.t.Helper()
	var payload string
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			f.t.Fatal(err)
		}
		payload = string(b)
	}
	req := httptest.NewRequest(method, path, strings.NewReader(payload))
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if session != "" {
		req.AddCookie(&http.Cookie{Name: f.auth.cookieName, Value: session})
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	for i := 0; i+1 < len(headers); i += 2 {
		req.Header.Set(headers[i], headers[i+1])
	}
	w := httptest.NewRecorder()
	f.handler.ServeHTTP(w, req)
	return w
}

func decode[T any](t *testing.T, w *httptest.ResponseRecorder) T {
	t.Helper()
	var v T
	if err := json.Unmarshal(w.Body.Bytes(), &v); err != nil {
		t.Fatalf("decode %q: %v", w.Body.String(), err)
	}
	return v
}

func errorCode(t *testing.T, w *httptest.ResponseRecorder) string {
	t.Helper()
	return decode[struct {
		Error struct{ Code string } `json:"error"`
	}](t, w).Error.Code
}

func (f *authFixture) signIn(username string) string {
	f.t.Helper()
	f.createUser(username, goodPassword)
	_, session := f.login(username, goodPassword, "")
	if session == "" {
		f.t.Fatal("sign-in failed")
	}
	return session
}

func (f *authFixture) newKey(session string) enrollmentResponse {
	f.t.Helper()
	w := f.api("POST", "/api/v1/enrollments", nil, session, "")
	if w.Code != http.StatusCreated {
		f.t.Fatalf("create enrollment = %d %s", w.Code, w.Body)
	}
	return decode[enrollmentResponse](f.t, w)
}

func (f *authFixture) exchange(key, name string) *httptest.ResponseRecorder {
	f.t.Helper()
	return f.api("POST", "/api/v1/enrollments/exchange", map[string]string{"key": key, "name": name}, "", "")
}

func (f *authFixture) enroll(session, name string) exchangeResponse {
	f.t.Helper()
	w := f.exchange(f.newKey(session).Key, name)
	if w.Code != http.StatusCreated {
		f.t.Fatalf("exchange = %d %s", w.Code, w.Body)
	}
	return decode[exchangeResponse](f.t, w)
}

func TestEnrollmentExchange(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	e := f.newKey(session)
	if len(e.Key) != 39 || e.Server != "https://push.example.com" || !e.ExpiresAt.Equal(f.clock.Add(enrollmentLifetime)) {
		t.Fatalf("enrollment = %+v", e)
	}
	uri, err := url.Parse(e.EnrollmentURI)
	if err != nil || uri.Scheme != "selfpush" || uri.Host != "enroll" ||
		uri.Query().Get("key") != normalizeCode(e.Key) || uri.Query().Get("server") != e.Server {
		t.Fatalf("enrollment URI = %s", e.EnrollmentURI)
	}

	// Lowercase and missing dashes are accepted, as people type them.
	w := f.exchange(strings.ToLower(normalizeCode(e.Key)), "  Pixel\u200b 8\n ")
	if w.Code != http.StatusCreated {
		t.Fatalf("exchange = %d %s", w.Code, w.Body)
	}
	got := decode[exchangeResponse](t, w)
	if got.Username != "alice" || got.TokenType != "Bearer" || got.Token == "" || got.Device.Name != "Pixel 8" || !got.Device.Current {
		t.Fatalf("exchange response = %+v", got)
	}

	w = f.api("GET", "/api/v1/me", nil, "", got.Token)
	me := decode[struct {
		Username string      `json:"username"`
		Device   *deviceJSON `json:"device"`
	}](t, w)
	if w.Code != 200 || me.Username != "alice" || me.Device == nil || me.Device.ID != got.Device.ID {
		t.Fatalf("me = %d %s", w.Code, w.Body)
	}

	if w := f.exchange(e.Key, "Replay"); w.Code != http.StatusGone || errorCode(t, w) != "ENROLLMENT_USED" {
		t.Fatalf("replay = %d %s", w.Code, w.Body)
	}
	if w := f.exchange("AAAA-AAAA-AAAA-AAAA-AAAA-AAAA-AAAA-AAAA", "Guess"); w.Code != http.StatusUnauthorized || errorCode(t, w) != "ENROLLMENT_INVALID" {
		t.Fatalf("unknown key = %d %s", w.Code, w.Body)
	}

	expired := f.newKey(session)
	f.clock = f.clock.Add(enrollmentLifetime)
	if w := f.exchange(expired.Key, "Late"); w.Code != http.StatusGone || errorCode(t, w) != "ENROLLMENT_EXPIRED" {
		t.Fatalf("expired = %d %s", w.Code, w.Body)
	}

	cancelled := f.newKey(session)
	if w := f.api("DELETE", "/api/v1/enrollments/"+cancelled.ID, nil, session, ""); w.Code != http.StatusNoContent {
		t.Fatalf("cancel = %d", w.Code)
	}
	if w := f.api("DELETE", "/api/v1/enrollments/"+cancelled.ID, nil, session, ""); w.Code != http.StatusNoContent {
		t.Fatalf("repeated cancel = %d", w.Code)
	}
	if w := f.exchange(cancelled.Key, "Cancelled"); w.Code != http.StatusGone || errorCode(t, w) != "ENROLLMENT_CANCELLED" {
		t.Fatalf("cancelled = %d %s", w.Code, w.Body)
	}
	if w := f.api("DELETE", "/api/v1/enrollments/"+e.ID, nil, session, ""); w.Code != http.StatusConflict || errorCode(t, w) != "ENROLLMENT_USED" {
		t.Fatalf("cancel used key = %d %s", w.Code, w.Body)
	}

	// A new key replaces the waiting one.
	first, second := f.newKey(session), f.newKey(session)
	if w := f.exchange(first.Key, "Old"); w.Code != http.StatusGone || errorCode(t, w) != "ENROLLMENT_CANCELLED" {
		t.Fatalf("replaced key = %d %s", w.Code, w.Body)
	}
	if w := f.exchange(second.Key, "New"); w.Code != http.StatusCreated {
		t.Fatalf("replacement key = %d %s", w.Code, w.Body)
	}

	for _, secret := range []string{e.Key, normalizeCode(e.Key), got.Token} {
		if strings.Contains(f.logs.String(), secret) {
			t.Fatal("logs must not contain enrollment keys or device tokens")
		}
	}
}

func TestEnrollmentRequests(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	key := f.newKey(session).Key
	for name, body := range map[string]string{
		"not JSON":     "key=" + key,
		"empty name":   `{"key":"` + key + `","name":" \t "}`,
		"long name":    `{"key":"` + key + `","name":"` + strings.Repeat("é", maxDeviceNameLen+1) + `"}`,
		"control only": `{"key":"` + key + `","name":"\u0000\u202e"}`,
	} {
		req := httptest.NewRequest("POST", "/api/v1/enrollments/exchange", strings.NewReader(body))
		w := httptest.NewRecorder()
		f.handler.ServeHTTP(w, req)
		if w.Code != http.StatusBadRequest || errorCode(t, w) != "INVALID_REQUEST" {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	if w := f.exchange(key, strings.Repeat("é", maxDeviceNameLen)); w.Code != http.StatusCreated {
		t.Fatalf("rejected requests must not consume the key: %d %s", w.Code, w.Body)
	}

	if w := f.api("POST", "/api/v1/enrollments", nil, "", ""); w.Code != http.StatusUnauthorized {
		t.Fatalf("anonymous API key = %d", w.Code)
	}
	if w := f.do("POST", "/devices/enrollments", nil, ""); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/login" {
		t.Fatalf("anonymous web key = %d", w.Code)
	}
	if w := f.do("POST", "/devices/enrollments", nil, session, "Sec-Fetch-Site", "cross-site"); w.Code != http.StatusForbidden {
		t.Fatalf("cross-site key = %d", w.Code)
	}
	device := f.enroll(session, "Phone")
	if w := f.api("POST", "/api/v1/enrollments", nil, "", device.Token); w.Code != http.StatusForbidden || errorCode(t, w) != "FORBIDDEN" {
		t.Fatalf("device-created key = %d %s", w.Code, w.Body)
	}

	limited := false
	for range 10 {
		if w := f.api("POST", "/api/v1/enrollments", nil, session, ""); w.Code == http.StatusTooManyRequests {
			limited = errorCode(t, w) == "RATE_LIMITED"
			break
		}
	}
	if !limited {
		t.Fatal("key generation was not rate limited")
	}
}

func TestConcurrentExchangeCreatesOneDevice(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	key := f.newKey(session).Key
	var wg sync.WaitGroup
	codes := make([]int, 8)
	for i := range codes {
		wg.Go(func() { codes[i] = f.exchange(key, "Racer").Code })
	}
	wg.Wait()
	created := 0
	for _, code := range codes {
		if code == http.StatusCreated {
			created++
		} else if code != http.StatusGone {
			t.Fatalf("racing exchange = %d", code)
		}
	}
	list := decode[struct{ Devices []deviceJSON }](t, f.api("GET", "/api/v1/devices", nil, session, ""))
	if created != 1 || len(list.Devices) != 1 {
		t.Fatalf("created %d, listed %d", created, len(list.Devices))
	}
}

func TestDeviceRevocation(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	bob := f.signIn("bob")
	phone, tablet := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet")
	bobs := f.enroll(bob, "Bob phone")

	list := decode[struct{ Devices []deviceJSON }](t, f.api("GET", "/api/v1/devices", nil, "", phone.Token))
	if len(list.Devices) != 2 {
		t.Fatalf("devices = %+v", list.Devices)
	}
	for _, d := range list.Devices {
		if d.Current != (d.ID == phone.Device.ID) {
			t.Fatalf("current flag = %+v", d)
		}
	}
	for _, path := range []string{"/api/v1/devices/" + bobs.Device.ID, "/api/v1/devices/missing"} {
		if w := f.api("GET", path, nil, alice, ""); w.Code != http.StatusNotFound {
			t.Fatalf("GET %s = %d", path, w.Code)
		}
		if w := f.api("DELETE", path, nil, alice, ""); w.Code != http.StatusNotFound {
			t.Fatalf("DELETE %s = %d", path, w.Code)
		}
	}
	if w := f.api("DELETE", "/api/v1/devices/"+tablet.Device.ID, nil, "", phone.Token); w.Code != http.StatusForbidden {
		t.Fatalf("device revoking another = %d", w.Code)
	}
	if w := f.api("DELETE", "/api/v1/devices/"+phone.Device.ID, nil, "", phone.Token); w.Code != http.StatusNoContent {
		t.Fatalf("device revoking itself = %d", w.Code)
	}
	if w := f.do("POST", "/devices/"+tablet.Device.ID+"/revoke", nil, alice); w.Code != http.StatusSeeOther {
		t.Fatalf("web revoke = %d", w.Code)
	}
	if w := f.do("POST", "/devices/"+tablet.Device.ID+"/revoke", nil, alice); w.Code != http.StatusSeeOther {
		t.Fatalf("repeated web revoke = %d", w.Code)
	}
	for _, token := range []string{phone.Token, tablet.Token} {
		for _, path := range []string{"/api/v1/me", "/api/v1/devices", deliveryItemPath} {
			if w := f.api("GET", path, nil, "", token); w.Code != http.StatusUnauthorized || errorCode(t, w) != "DEVICE_REVOKED" {
				t.Fatalf("revoked %s = %d %s", path, w.Code, w.Body)
			}
		}
	}
	if w := f.api("GET", deliveryItemPath, nil, "", bobs.Token); w.Code != http.StatusOK {
		t.Fatalf("active device item = %d %s", w.Code, w.Body)
	}
	if w := f.api("GET", "/api/v1/me", nil, "", "not-a-token"); w.Code != http.StatusUnauthorized || errorCode(t, w) != "UNAUTHENTICATED" {
		t.Fatalf("unknown token = %d %s", w.Code, w.Body)
	}
	if list := decode[struct{ Devices []deviceJSON }](t, f.api("GET", "/api/v1/devices", nil, alice, "")); len(list.Devices) != 0 {
		t.Fatalf("revoked devices listed: %+v", list.Devices)
	}
	// Deleting the account removes its devices.
	if _, err := f.auth.db.Exec("DELETE FROM users WHERE id = 'bob-id'"); err != nil {
		t.Fatal(err)
	}
	if w := f.api("GET", "/api/v1/me", nil, "", bobs.Token); w.Code != http.StatusUnauthorized || errorCode(t, w) != "UNAUTHENTICATED" {
		t.Fatalf("deleted account token = %d %s", w.Code, w.Body)
	}
}

func TestDeviceLastSeen(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	phone := f.enroll(session, "Phone")
	lastSeen := func() time.Time {
		return decode[deviceJSON](t, f.api("GET", "/api/v1/devices/"+phone.Device.ID, nil, session, "")).LastSeenAt
	}
	start := lastSeen()
	f.clock = f.clock.Add(deviceTouchInterval - time.Second)
	f.api("GET", "/api/v1/me", nil, "", phone.Token)
	if !lastSeen().Equal(start) {
		t.Fatal("last seen must not be written on every request")
	}
	f.clock = f.clock.Add(time.Second)
	f.api("GET", "/api/v1/me", nil, "", phone.Token)
	if !lastSeen().Equal(f.clock.UTC()) {
		t.Fatalf("last seen = %v, want %v", lastSeen(), f.clock.UTC())
	}
}

func TestDevicesPage(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	if w := f.do("GET", "/devices", nil, ""); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/login" {
		t.Fatalf("anonymous page = %d", w.Code)
	}
	session := f.signIn("alice")
	if w := f.do("GET", "/", nil, session); !strings.Contains(w.Body.String(), `href="/devices"`) {
		t.Fatal("home page must link to devices")
	}
	w := f.do("GET", "/devices", nil, session)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "No devices are enrolled.") {
		t.Fatalf("empty page = %d", w.Code)
	}

	w = f.do("POST", "/devices/enrollments", nil, session)
	body := w.Body.String()
	if w.Code != 200 || !strings.Contains(body, `<svg xmlns="http://www.w3.org/2000/svg" class="qr"`) || !strings.Contains(body, `href="selfpush://enroll?key=`) ||
		!strings.Contains(body, "https://push.example.com") || w.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("new key page = %d %s", w.Code, body)
	}
	start := strings.Index(body, `<code class="key">`) + len(`<code class="key">`)
	key := body[start : start+39]
	if w := f.do("GET", "/devices", nil, session); strings.Contains(w.Body.String(), key) || !strings.Contains(w.Body.String(), "Cancel waiting key") {
		t.Fatal("the key must be shown only once, then listed as waiting")
	}
	if w := f.exchange(key, "Pixel <8>"); w.Code != http.StatusCreated {
		t.Fatalf("exchange web key = %d %s", w.Code, w.Body)
	}
	w = f.do("GET", "/devices", nil, session)
	if !strings.Contains(w.Body.String(), "Pixel &lt;8&gt;") || strings.Contains(w.Body.String(), "Cancel waiting key") {
		t.Fatalf("device not listed: %s", w.Body)
	}
	if w := f.do("POST", "/devices/missing/revoke", nil, session); w.Code != http.StatusNotFound {
		t.Fatalf("revoke missing = %d", w.Code)
	}
	if w := f.do("POST", "/devices/enrollments/missing/cancel", nil, session); w.Code != http.StatusNotFound {
		t.Fatalf("cancel missing = %d", w.Code)
	}
}

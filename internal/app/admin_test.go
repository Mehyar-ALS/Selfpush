package app

import (
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"net/url"
	"slices"
	"strings"
	"testing"
	"time"
)

// member creates an ordinary account with a password and signs it in.
func (f *authFixture) member(username string) string {
	f.t.Helper()
	_, err := f.auth.db.Exec("INSERT INTO users (id, username, password_hash, is_admin, created_at, updated_at) VALUES (?, ?, ?, 0, 0, 0)",
		username+"-id", username, hashPassword(testArgonParams, goodPassword))
	if err != nil {
		f.t.Fatal(err)
	}
	_, session := f.login(username, goodPassword, "")
	if session == "" {
		f.t.Fatal("sign-in failed")
	}
	return session
}

func (f *authFixture) userID(username string) string {
	f.t.Helper()
	var id string
	if err := f.auth.db.QueryRow("SELECT id FROM users WHERE username = ?", username).Scan(&id); err != nil {
		f.t.Fatal(err)
	}
	return id
}

func (f *authFixture) post(path, session string, form url.Values) *httptest.ResponseRecorder {
	f.t.Helper()
	if form == nil {
		form = url.Values{}
	}
	return f.do("POST", path, form, session)
}

func (f *authFixture) auditActions(target string) []string {
	f.t.Helper()
	rows, err := f.auth.db.Query("SELECT action FROM audit_log WHERE target_name = ? ORDER BY seq", target)
	if err != nil {
		f.t.Fatal(err)
	}
	out, err := scanStrings(rows)
	if err != nil {
		f.t.Fatal(err)
	}
	return out
}

// inviteCode returns the code an invite page displays.
func inviteCode(t *testing.T, w *httptest.ResponseRecorder) string {
	t.Helper()
	code := between(w.Body.String(), `<code class="key">`, "</code>")
	if code == "" {
		t.Fatalf("no invite code in %d %s", w.Code, w.Body)
	}
	return code
}

func TestAdminDeviceRevocationClearsCryptoKeys(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	adminSession := f.signIn("admin")
	accountID := f.userID("admin")
	first := f.enroll(adminSession, "Phone")
	second := f.enroll(adminSession, "Tablet")

	for i, device := range []exchangeResponse{first, second} {
		encryptionKey := make([]byte, cryptoKeySize)
		signingKey := make([]byte, cryptoKeySize)
		encryptionKey[0], signingKey[0] = byte(i+1), byte(i+3)
		keys := cryptoKeyRequest{
			EncryptionPublicKey: base64.RawURLEncoding.EncodeToString(encryptionKey),
			SigningPublicKey:    base64.RawURLEncoding.EncodeToString(signingKey),
		}
		if w := f.api("PUT", "/api/v1/devices/"+device.Device.ID+"/crypto-keys", keys, "", device.Token); w.Code != http.StatusNoContent {
			t.Fatalf("register keys for %s = %d %s", device.Device.ID, w.Code, w.Body)
		}
	}

	if w := f.post("/admin/accounts/"+accountID+"/devices/"+first.Device.ID+"/revoke", adminSession, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("admin revoke one device = %d %s", w.Code, w.Body)
	}
	var remaining int
	if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM device_crypto_keys WHERE device_id = ?", first.Device.ID).Scan(&remaining); err != nil {
		t.Fatal(err)
	}
	if remaining != 0 {
		t.Fatalf("individually revoked device retains crypto keys: %d", remaining)
	}
	if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM device_crypto_keys WHERE device_id = ?", second.Device.ID).Scan(&remaining); err != nil {
		t.Fatal(err)
	}
	if remaining != 1 {
		t.Fatalf("revoking one device changed another device's keys: %d", remaining)
	}

	if w := f.post("/admin/accounts/"+accountID+"/devices/revoke", adminSession, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("admin revoke all devices = %d %s", w.Code, w.Body)
	}
	if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM device_crypto_keys WHERE device_id IN (?, ?)", first.Device.ID, second.Device.ID).Scan(&remaining); err != nil {
		t.Fatal(err)
	}
	if remaining != 0 {
		t.Fatalf("revoke-all leaves crypto keys: %d", remaining)
	}
}

func TestAdminRequiresAdministrator(t *testing.T) {
	f, op := oidcFixture(t, t.TempDir(), LoginLocal)
	admin, bob := f.signIn("mehyar"), f.member("bob")
	bobID, adminID := f.userID("bob"), f.userID("mehyar")
	if w := f.do("GET", "/admin", nil, ""); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/login" {
		t.Fatalf("anonymous = %d", w.Code)
	}
	for _, path := range []string{"/admin", "/admin/accounts/" + bobID} {
		if w := f.do("GET", path, nil, bob); w.Code != http.StatusNotFound {
			t.Fatalf("member GET %s = %d", path, w.Code)
		}
	}
	for _, action := range []string{"disable", "sessions/revoke", "devices/revoke", "link-invite", "password-invite", "unlink", "delete"} {
		path := "/admin/accounts/" + adminID + "/" + action
		if w := f.post(path, bob, nil); w.Code != http.StatusNotFound {
			t.Fatalf("member POST %s = %d", path, w.Code)
		}
	}
	if w := f.post("/admin/accounts", bob, url.Values{"username": {"eve"}}); w.Code != http.StatusNotFound {
		t.Fatalf("member create = %d", w.Code)
	}
	if f.count("audit_log") != 0 || f.count("invites") != 0 || f.count("users") != 2 {
		t.Fatal("refused requests must change nothing")
	}
	if w := f.do("POST", "/admin/accounts/"+bobID+"/disable", url.Values{}, admin,
		"Origin", "https://evil.example", "Sec-Fetch-Site", "cross-site"); w.Code != http.StatusForbidden {
		t.Fatalf("cross-site admin post = %d", w.Code)
	}
	w := f.do("GET", "/admin", nil, admin)
	page := w.Body.String()
	if w.Code != http.StatusOK || !strings.Contains(page, `href="/admin/accounts/`+bobID+`"`) ||
		!strings.Contains(page, "APP_OIDC_ISSUER") || !strings.Contains(page, op.issuer()) ||
		!strings.Contains(page, "set (not shown)") || strings.Contains(page, testClientSecret) {
		t.Fatalf("admin page = %d %s", w.Code, page)
	}
	if !strings.Contains(f.do("GET", "/inbox", nil, admin).Body.String(), `href="/admin"`) ||
		strings.Contains(f.do("GET", "/inbox", nil, bob).Body.String(), `href="/admin"`) {
		t.Fatal("only administrators see the Admin tab")
	}
	if w := f.do("GET", "/admin/accounts/missing", nil, admin); w.Code != http.StatusNotFound {
		t.Fatalf("unknown account = %d", w.Code)
	}
}

func TestAdminCreatesLocalAccount(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	admin := f.signIn("mehyar")
	for name, tc := range map[string]struct {
		username string
		code     int
	}{"invalid": {"Bad Name!", http.StatusBadRequest}, "taken": {"mehyar", http.StatusConflict}} {
		if w := f.post("/admin/accounts", admin, url.Values{"username": {tc.username}}); w.Code != tc.code {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	w := f.post("/admin/accounts", admin, url.Values{"username": {" Bob "}})
	if w.Code != http.StatusCreated || !strings.Contains(w.Body.String(), "https://push.example.com/account/setup#") {
		t.Fatalf("create = %d %s", w.Code, w.Body)
	}
	code := inviteCode(t, w)
	if strings.Contains(f.do("GET", "/admin", nil, admin).Body.String(), code) {
		t.Fatal("the code is shown only once")
	}
	if strings.Contains(f.logs.String(), code) || strings.Contains(f.logs.String(), normalizeCode(code)) {
		t.Fatal("logs must not contain setup codes")
	}
	// The account exists but cannot sign in before it is set up.
	if w, _ := f.login("bob", "", ""); w.Code != http.StatusUnauthorized {
		t.Fatalf("login before setup = %d", w.Code)
	}
	setup := func(code, password, confirm string) *httptest.ResponseRecorder {
		return f.post("/account/setup", "", url.Values{"code": {code}, "password": {password}, "confirm": {confirm}})
	}
	if w := f.do("GET", "/account/setup", nil, ""); w.Code != http.StatusOK ||
		!strings.Contains(w.Header().Get("Content-Security-Policy"), "script-src 'self'") {
		t.Fatalf("setup page = %d", w.Code)
	}
	for name, w := range map[string]*httptest.ResponseRecorder{
		"wrong code": setup("AAAA-BBBB", goodPassword, goodPassword),
		"weak":       setup(code, "short", "short"),
		"mismatch":   setup(code, goodPassword, otherPassword),
	} {
		if w.Code != http.StatusBadRequest || f.sessionCookie(w) != nil {
			t.Fatalf("%s = %d", name, w.Code)
		}
	}
	w = setup(strings.ToLower(code), goodPassword, goodPassword)
	if w.Code != http.StatusSeeOther || f.sessionCookie(w) == nil {
		t.Fatalf("setup = %d %s", w.Code, w.Body)
	}
	if me := f.whoami(f.sessionCookie(w).Value); me.Username != "bob" || me.IsAdmin {
		t.Fatalf("me = %+v", me)
	}
	if w := setup(code, otherPassword, otherPassword); w.Code != http.StatusBadRequest {
		t.Fatalf("reused code = %d", w.Code)
	}
	if _, session := f.login("bob", goodPassword, ""); session == "" {
		t.Fatal("the chosen password must sign in")
	}
	// A set-up account never gets another code: it would hand it to the admin.
	bobID := f.userID("bob")
	if w := f.post("/admin/accounts/"+bobID+"/password-invite", admin, nil); w.Code != http.StatusConflict {
		t.Fatalf("code for a used account = %d", w.Code)
	}
	if got := f.auditActions("bob"); !slices.Equal(got, []string{"account.create", "invite.password.create", "account.password.set"}) {
		t.Fatalf("audit = %v", got)
	}

	// A new code replaces the old one; codes expire after a day.
	first := inviteCode(t, f.post("/admin/accounts", admin, url.Values{"username": {"carol"}}))
	carolID := f.userID("carol")
	second := inviteCode(t, f.post("/admin/accounts/"+carolID+"/password-invite", admin, nil))
	if w := setup(first, goodPassword, goodPassword); w.Code != http.StatusBadRequest {
		t.Fatalf("replaced code = %d", w.Code)
	}
	f.clock = f.clock.Add(passwordInviteLifetime + time.Second)
	if w := setup(second, goodPassword, goodPassword); w.Code != http.StatusBadRequest {
		t.Fatalf("expired code = %d", w.Code)
	}
	third := inviteCode(t, f.post("/admin/accounts/"+carolID+"/password-invite", admin, nil))
	page := f.do("GET", "/admin/accounts/"+carolID, nil, admin).Body.String()
	inviteID := between(page, "/invites/", "/cancel")
	if w := f.post("/admin/accounts/"+carolID+"/invites/"+inviteID+"/cancel", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("cancel = %d", w.Code)
	}
	if w := setup(third, goodPassword, goodPassword); w.Code != http.StatusBadRequest {
		t.Fatalf("cancelled code = %d", w.Code)
	}
	if w := f.post("/admin/accounts/"+f.userID("mehyar")+"/password-invite", admin, nil); w.Code != http.StatusConflict {
		t.Fatalf("own account = %d", w.Code)
	}
}

func TestAdminDisableAccount(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	admin, bob := f.signIn("mehyar"), f.member("bob")
	bobID := f.userID("bob")
	phone := f.enroll(bob, "Phone")
	pending := f.newKey(bob)
	srv := httptest.NewServer(f.handler)
	defer srv.Close()
	stream := f.openLive(srv, "", phone.Token)

	if w := f.post("/admin/accounts/"+f.userID("mehyar")+"/disable", admin, nil); w.Code != http.StatusConflict {
		t.Fatalf("disable self = %d", w.Code)
	}
	if w := f.post("/admin/accounts/"+bobID+"/disable", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("disable = %d %s", w.Code, w.Body)
	}
	waitClosed(t, stream)
	if f.me(bob) != http.StatusUnauthorized {
		t.Fatal("the session must end")
	}
	if w, session := f.login("bob", goodPassword, ""); w.Code != http.StatusUnauthorized || session != "" {
		t.Fatalf("login while disabled = %d", w.Code)
	}
	w := f.api("GET", "/api/v1/devices", nil, "", phone.Token)
	if w.Code != http.StatusForbidden || errorCode(t, w) != "ACCOUNT_DISABLED" {
		t.Fatalf("device while disabled = %d %s", w.Code, w.Body)
	}
	if w := f.exchange(pending.Key, "Tablet"); w.Code == http.StatusCreated {
		t.Fatal("a disabled account's pending key must not enroll")
	}
	if page := f.do("GET", "/admin/accounts/"+bobID, nil, admin).Body.String(); !strings.Contains(page, "Disabled since") {
		t.Fatalf("page = %s", page)
	}
	if w := f.post("/admin/accounts/"+bobID+"/enable", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("enable = %d", w.Code)
	}
	if w := f.api("GET", "/api/v1/devices", nil, "", phone.Token); w.Code != http.StatusOK {
		t.Fatalf("device after enabling = %d", w.Code)
	}
	if f.me(bob) != http.StatusUnauthorized {
		t.Fatal("ended sessions stay ended")
	}
	if _, session := f.login("bob", goodPassword, ""); session == "" {
		t.Fatal("an enabled account signs in")
	}
	// Repeating a request is harmless and records nothing new.
	f.post("/admin/accounts/"+bobID+"/enable", admin, nil)
	if got := f.auditActions("bob"); !slices.Equal(got, []string{"account.disable", "account.enable"}) {
		t.Fatalf("audit = %v", got)
	}
}

func TestAdminRevokesSessionsAndDevices(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	admin, bob, alice := f.signIn("mehyar"), f.member("bob"), f.member("alice")
	_, bob2 := f.login("bob", goodPassword, "")
	bobID := f.userID("bob")
	phone, tablet := f.enroll(bob, "Phone"), f.enroll(bob, "Tablet")
	laptop, alicePhone := f.enroll(bob, "Laptop"), f.enroll(alice, "Alice phone")

	if w := f.post("/admin/accounts/"+bobID+"/sessions/revoke", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("revoke sessions = %d", w.Code)
	}
	if f.me(bob) != http.StatusUnauthorized || f.me(bob2) != http.StatusUnauthorized || f.me(alice) != http.StatusOK {
		t.Fatal("only bob's sessions end")
	}
	if w := f.api("GET", "/api/v1/devices", nil, "", phone.Token); w.Code != http.StatusOK {
		t.Fatalf("devices keep working = %d", w.Code)
	}
	if w := f.post("/admin/accounts/"+bobID+"/devices/"+alicePhone.Device.ID+"/revoke", admin, nil); w.Code != http.StatusNotFound {
		t.Fatalf("another account's device = %d", w.Code)
	}
	if w := f.post("/admin/accounts/"+bobID+"/devices/"+phone.Device.ID+"/revoke", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("revoke device = %d", w.Code)
	}
	if errorCode(t, f.api("GET", "/api/v1/devices", nil, "", phone.Token)) != "DEVICE_REVOKED" {
		t.Fatal("the device must be revoked")
	}
	if w := f.post("/admin/accounts/"+bobID+"/devices/revoke", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("revoke all = %d", w.Code)
	}
	for _, token := range []string{tablet.Token, laptop.Token} {
		if errorCode(t, f.api("GET", "/api/v1/devices", nil, "", token)) != "DEVICE_REVOKED" {
			t.Fatal("all of bob's devices must be revoked")
		}
	}
	if w := f.api("GET", "/api/v1/devices", nil, "", alicePhone.Token); w.Code != http.StatusOK {
		t.Fatal("alice's device is untouched")
	}
	got := f.auditActions("bob")
	if !slices.Equal(got, []string{"account.sessions.revoke", "device.revoke", "account.devices.revoke"}) {
		t.Fatalf("audit = %v", got)
	}
	var detail string
	f.auth.db.QueryRow("SELECT detail FROM audit_log WHERE action = 'account.devices.revoke'").Scan(&detail)
	if detail != "2 devices" {
		t.Fatalf("detail = %q", detail)
	}
}

// startLinkInvite redeems a link invite code up to the provider redirect.
func (f *authFixture) startLinkInvite(code string) authRequest {
	f.t.Helper()
	w := f.post("/link", "", url.Values{"code": {code}})
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `name="confirm" value="yes"`) {
		f.t.Fatalf("check code = %d %s", w.Code, w.Body)
	}
	w = f.post("/link", "", url.Values{"code": {code}, "confirm": {"yes"}})
	if w.Code != http.StatusSeeOther {
		f.t.Fatalf("confirm = %d %s", w.Code, w.Body)
	}
	return f.authRequestFrom(w)
}

func TestAdminLinkInvite(t *testing.T) {
	dir := t.TempDir()
	f, op := oidcFixture(t, dir, LoginLocal)
	admin, bob := f.signIn("mehyar"), f.member("bob")
	f.member("carol")
	bobID, carolID := f.userID("bob"), f.userID("carol")
	phone := f.enroll(bob, "Phone")

	w := f.post("/admin/accounts/"+bobID+"/link-invite", admin, nil)
	if w.Code != http.StatusCreated || !strings.Contains(w.Body.String(), "https://push.example.com/link#") {
		t.Fatalf("invite = %d %s", w.Code, w.Body)
	}
	code := inviteCode(t, w)
	if w := f.do("GET", "/link", nil, ""); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `src="/code.js"`) {
		t.Fatalf("link page = %d", w.Code)
	}
	if w := f.post("/link", "", url.Values{"code": {code}}); !strings.Contains(w.Body.String(), "<strong>bob</strong>") {
		t.Fatalf("the confirmation must name the account: %s", w.Body)
	}
	if w := f.post("/link", "", url.Values{"code": {"WRONG"}, "confirm": {"yes"}}); w.Code != http.StatusBadRequest {
		t.Fatalf("wrong code = %d", w.Code)
	}

	// An identity outside the allowed groups is refused without using the invite.
	ar := f.startLinkInvite(code)
	if w := f.callback(ar.cookie, op.approve(ar, "sub-bob", "bob", "other"), ""); w.Code != http.StatusForbidden {
		t.Fatalf("unadmitted = %d", w.Code)
	}
	users, sessions := f.count("users"), f.count("sessions")
	ar = f.startLinkInvite(code)
	w = f.callback(ar.cookie, op.approve(ar, "sub-bob", "someone", "selfpush", "selfpush-admins"), "")
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), "linked to the Selfpush account <strong>bob</strong>") {
		t.Fatalf("link = %d %s", w.Code, w.Body)
	}
	if f.sessionCookie(w) != nil || f.count("sessions") != sessions || f.count("users") != users {
		t.Fatal("linking proves identity only: no session and no new account")
	}
	var owner string
	if err := f.auth.db.QueryRow("SELECT user_id FROM identities WHERE subject = 'sub-bob'").Scan(&owner); err != nil || owner != bobID {
		t.Fatalf("identity owner = %q, %v", owner, err)
	}
	if me := f.whoami(bob); me.IsAdmin {
		t.Fatal("linking must never grant administrator rights")
	}
	if w := f.post("/link", "", url.Values{"code": {code}}); w.Code != http.StatusBadRequest {
		t.Fatalf("replayed invite = %d", w.Code)
	}
	if w := f.post("/admin/accounts/"+bobID+"/link-invite", admin, nil); w.Code != http.StatusConflict {
		t.Fatalf("invite for a linked account = %d", w.Code)
	}

	// An identity that belongs to another account is never moved or merged.
	carolCode := inviteCode(t, f.post("/admin/accounts/"+carolID+"/link-invite", admin, nil))
	ar = f.startLinkInvite(carolCode)
	if w := f.callback(ar.cookie, op.approve(ar, "sub-bob", "bob", "selfpush"), ""); w.Code != http.StatusConflict ||
		!strings.Contains(w.Body.String(), "&#34;bob&#34;") {
		t.Fatalf("taken identity = %d %s", w.Code, w.Body)
	}
	if f.count("identities") != 1 {
		t.Fatal("a conflict must not change identities")
	}
	// The conflict did not use the invite; cancelling it between start and
	// callback stops it.
	ar = f.startLinkInvite(carolCode)
	page := f.do("GET", "/admin/accounts/"+carolID, nil, admin).Body.String()
	f.post("/admin/accounts/"+carolID+"/invites/"+between(page, "/invites/", "/cancel")+"/cancel", admin, nil)
	if w := f.callback(ar.cookie, op.approve(ar, "sub-carol", "carol", "selfpush"), ""); w.Code != http.StatusBadRequest {
		t.Fatalf("cancelled during sign-in = %d", w.Code)
	}
	expiring := inviteCode(t, f.post("/admin/accounts/"+carolID+"/link-invite", admin, nil))
	f.clock = f.clock.Add(linkInviteLifetime + time.Second)
	if w := f.post("/link", "", url.Values{"code": {expiring}}); w.Code != http.StatusBadRequest {
		t.Fatalf("expired invite = %d", w.Code)
	}
	if got := f.auditActions("bob"); !slices.Equal(got, []string{"invite.link.create", "identity.link"}) {
		t.Fatalf("audit = %v", got)
	}

	// In OIDC mode the linked identity reaches bob's account and devices;
	// a fresh link invite there also works without a session.
	o, err := newConfigFixture(t, dir, oidcConfig(op, LoginOIDC))
	if err != nil {
		t.Fatal(err)
	}
	o.clock = f.clock
	_, bobSession := o.oidcLogin(op, "sub-bob", "renamed", "selfpush")
	if me := o.whoami(bobSession); me.Username != "bob" || me.IsAdmin {
		t.Fatalf("me = %+v", me)
	}
	list := decode[struct{ Devices []deviceJSON }](t, o.api("GET", "/api/v1/devices", nil, "", phone.Token))
	if len(list.Devices) != 1 || list.Devices[0].ID != phone.Device.ID {
		t.Fatalf("devices = %+v", list.Devices)
	}
	_, adminSession := o.oidcLogin(op, "sub-admin", "boss", "selfpush-admins")
	carolCode = inviteCode(t, o.post("/admin/accounts/"+carolID+"/link-invite", adminSession, nil))
	ar = o.startLinkInvite(carolCode)
	w = o.callback(ar.cookie, op.approve(ar, "sub-carol", "carol", "selfpush"), "")
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `href="/login"`) || o.sessionCookie(w) != nil {
		t.Fatalf("OIDC-mode link = %d %s", w.Code, w.Body)
	}
	_, carolSession := o.oidcLogin(op, "sub-carol", "carol", "selfpush")
	if o.whoami(carolSession).Username != "carol" {
		t.Fatal("carol signs in to her existing account")
	}
	if w := o.do("POST", "/admin/accounts", url.Values{"username": {"dave"}}, adminSession); w.Code != http.StatusNotFound {
		t.Fatalf("local accounts in OIDC mode = %d", w.Code)
	}
	if w := o.do("GET", "/account/setup", nil, ""); w.Code != http.StatusNotFound {
		t.Fatalf("account setup in OIDC mode = %d", w.Code)
	}
}

func TestAdminUnlinkAndDelete(t *testing.T) {
	f, op := oidcFixture(t, t.TempDir(), LoginOIDC)
	_, admin := f.oidcLogin(op, "sub-admin", "boss", "selfpush-admins")
	_, bob := f.oidcLogin(op, "sub-bob", "bob", "selfpush")
	adminID, bobID := f.userID("boss"), f.userID("bob")
	f.mustSend(bob, "", "k1", note("hello"))
	// An accidental first sign-in creates an empty account; deleting it frees
	// the identity for a link invite.
	_, stray := f.oidcLogin(op, "sub-stray", "stray", "selfpush")
	strayID := f.userID("stray")
	if f.me(stray) != http.StatusOK {
		t.Fatal("stray account signs in")
	}
	for name, path := range map[string]string{
		"self":     "/admin/accounts/" + adminID + "/delete",
		"has data": "/admin/accounts/" + bobID + "/delete",
		"unlink":   "/admin/accounts/" + adminID + "/unlink",
	} {
		if w := f.post(path, admin, nil); w.Code != http.StatusConflict {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	if w := f.post("/admin/accounts/"+strayID+"/delete", admin, nil); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/admin" {
		t.Fatalf("delete = %d %s", w.Code, w.Body)
	}
	if f.me(stray) != http.StatusUnauthorized || f.count("users") != 2 || f.count("identities") != 2 {
		t.Fatal("the stray account, its session, and its identity must be gone")
	}
	if w := f.post("/admin/accounts/"+bobID+"/unlink", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("unlink = %d", w.Code)
	}
	if f.me(bob) != http.StatusUnauthorized {
		t.Fatal("unlinking in OIDC mode ends sessions")
	}
	// The identity is free again; signing in now creates a new account
	// instead of reaching bob's data.
	_, again := f.oidcLogin(op, "sub-bob", "bob", "selfpush")
	if me := f.whoami(again); me.Username == "bob" {
		t.Fatalf("unlinked identity reached the old account: %+v", me)
	}
	if got := f.auditActions("stray"); !slices.Equal(got, []string{"account.create", "account.delete"}) {
		t.Fatalf("stray audit = %v", got)
	}
	if got := f.auditActions("bob"); !slices.Equal(got, []string{"account.create", "identity.unlink"}) {
		t.Fatalf("bob audit = %v", got)
	}
}

func TestAuditRecordsIdentityChangesAndExpires(t *testing.T) {
	f, op := oidcFixture(t, t.TempDir(), LoginOIDC)
	f.oidcLogin(op, "sub-a", "anna", "selfpush")
	f.oidcLogin(op, "sub-a", "anna", "selfpush", "selfpush-admins")
	f.oidcLogin(op, "sub-a", "anna", "selfpush-admins")
	f.oidcLogin(op, "sub-a", "anna", "selfpush")
	got := f.auditActions("anna")
	if !slices.Equal(got, []string{"account.create", "account.admin.grant", "account.admin.revoke"}) {
		t.Fatalf("audit = %v", got)
	}
	f.clock = f.clock.Add(auditRetention + time.Hour)
	f.oidcLogin(op, "sub-b", "ben", "selfpush")
	if f.count("audit_log") != 1 {
		t.Fatalf("old entries must expire: %d left", f.count("audit_log"))
	}
	l := mustFixture(t, t.TempDir(), "")
	w := l.post("/setup", "", url.Values{"code": {l.setupCode()}, "username": {"root"}, "password": {goodPassword}, "confirm": {goodPassword}})
	if w.Code != http.StatusSeeOther {
		t.Fatalf("bootstrap = %d %s", w.Code, w.Body)
	}
	var actorName string
	if err := l.auth.db.QueryRow("SELECT actor_name FROM audit_log WHERE action = 'account.create'").Scan(&actorName); err != nil || actorName != "operator" {
		t.Fatalf("bootstrap actor = %q, %v", actorName, err)
	}
}

func TestAdminDisableBlocksAutheliaSignIn(t *testing.T) {
	f, op := oidcFixture(t, t.TempDir(), LoginOIDC)
	_, admin := f.oidcLogin(op, "sub-admin", "boss", "selfpush-admins")
	_, bob := f.oidcLogin(op, "sub-bob", "bob", "selfpush")
	bobID := f.userID("bob")
	if w := f.post("/admin/accounts/"+bobID+"/disable", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("disable = %d", w.Code)
	}
	w, session := f.oidcLogin(op, "sub-bob", "bob", "selfpush")
	if w.Code != http.StatusForbidden || session != "" || !strings.Contains(w.Body.String(), "disabled") {
		t.Fatalf("disabled sign-in = %d %s", w.Code, w.Body)
	}
	if f.me(bob) != http.StatusUnauthorized || f.count("users") != 2 {
		t.Fatal("a disabled account neither signs in nor gets a replacement account")
	}
	if w := f.post("/admin/accounts/"+bobID+"/unlink", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("unlink = %d", w.Code)
	}
	if w := f.post("/admin/accounts/"+bobID+"/link-invite", admin, nil); w.Code != http.StatusConflict {
		t.Fatalf("invite for a disabled account = %d", w.Code)
	}
}

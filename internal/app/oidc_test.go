package app

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/go-jose/go-jose/v4"
)

const (
	testClientID     = "selfpush"
	testClientSecret = "test-client-secret-of-at-least-32-bytes"
)

// fakeOP is a minimal OpenID provider: discovery, JWKS, token, and UserInfo.
type fakeOP struct {
	t     *testing.T
	srv   *httptest.Server
	clock func() time.Time

	mu        sync.Mutex
	down      bool
	published []jose.JSONWebKey
	signKey   jose.JSONWebKey
	hmac      bool
	codes     map[string]opGrant
	tokens    map[string]opGrant
	// claims and userinfo, when set, edit the next responses.
	claims   func(map[string]any)
	userinfo func(map[string]any)
}

type opGrant struct {
	sub, username string
	groups        []string
	nonce         string
	challenge     string
	redirect      string
}

func newFakeOP(t *testing.T, clock func() time.Time) *fakeOP {
	op := &fakeOP{t: t, clock: clock, codes: map[string]opGrant{}, tokens: map[string]opGrant{}}
	op.signKey = op.newKey()
	op.published = []jose.JSONWebKey{op.signKey.Public()}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /.well-known/openid-configuration", op.handleDiscovery)
	mux.HandleFunc("GET /jwks", func(w http.ResponseWriter, r *http.Request) {
		op.mu.Lock()
		defer op.mu.Unlock()
		writeJSON(w, http.StatusOK, jose.JSONWebKeySet{Keys: op.published})
	})
	mux.HandleFunc("POST /token", op.handleToken)
	mux.HandleFunc("GET /userinfo", op.handleUserInfo)
	op.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		op.mu.Lock()
		down := op.down
		op.mu.Unlock()
		if down {
			http.Error(w, "down", http.StatusBadGateway)
			return
		}
		mux.ServeHTTP(w, r)
	}))
	t.Cleanup(op.srv.Close)
	return op
}

func (op *fakeOP) issuer() string { return op.srv.URL }

func (op *fakeOP) newKey() jose.JSONWebKey {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		op.t.Fatal(err)
	}
	return jose.JSONWebKey{Key: priv, KeyID: rand.Text(), Algorithm: string(jose.ES256), Use: "sig"}
}

func (op *fakeOP) set(edit func(op *fakeOP)) {
	op.mu.Lock()
	defer op.mu.Unlock()
	edit(op)
}

// grant registers what the provider will assert for the next code.
func (op *fakeOP) grant(g opGrant) string {
	op.mu.Lock()
	defer op.mu.Unlock()
	code := rand.Text()
	op.codes[code] = g
	return code
}

func (op *fakeOP) handleDiscovery(w http.ResponseWriter, r *http.Request) {
	iss := op.issuer()
	writeJSON(w, http.StatusOK, map[string]any{
		"issuer":                                iss,
		"authorization_endpoint":                iss + "/authorize",
		"token_endpoint":                        iss + "/token",
		"userinfo_endpoint":                     iss + "/userinfo",
		"jwks_uri":                              iss + "/jwks",
		"response_types_supported":              []string{"code"},
		"subject_types_supported":               []string{"public"},
		"id_token_signing_alg_values_supported": []string{"ES256", "HS256"},
		"code_challenge_methods_supported":      []string{"S256"},
	})
}

func (op *fakeOP) handleToken(w http.ResponseWriter, r *http.Request) {
	id, secret, ok := r.BasicAuth()
	if !ok || id != testClientID || secret != testClientSecret {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "invalid_client"})
		return
	}
	op.mu.Lock()
	defer op.mu.Unlock()
	g, found := op.codes[r.PostFormValue("code")]
	delete(op.codes, r.PostFormValue("code"))
	sum := sha256.Sum256([]byte(r.PostFormValue("code_verifier")))
	if r.PostFormValue("grant_type") != "authorization_code" || !found || r.PostFormValue("redirect_uri") != g.redirect ||
		base64.RawURLEncoding.EncodeToString(sum[:]) != g.challenge {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_grant"})
		return
	}
	access := rand.Text()
	op.tokens[access] = g
	atHash := sha256.Sum256([]byte(access))
	now := op.clock()
	claims := map[string]any{
		"iss":     op.issuer(),
		"sub":     g.sub,
		"aud":     testClientID,
		"iat":     now.Unix(),
		"exp":     now.Add(5 * time.Minute).Unix(),
		"nonce":   g.nonce,
		"at_hash": base64.RawURLEncoding.EncodeToString(atHash[:16]),
	}
	if op.claims != nil {
		op.claims(claims)
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"access_token": access, "token_type": "Bearer", "expires_in": 300, "id_token": op.sign(claims),
	})
}

// sign runs on server goroutines, so it reports errors without t.Fatal.
func (op *fakeOP) sign(claims map[string]any) string {
	key := jose.SigningKey{Algorithm: jose.ES256, Key: op.signKey}
	if op.hmac {
		key = jose.SigningKey{Algorithm: jose.HS256, Key: []byte(testClientSecret)}
	}
	signer, err := jose.NewSigner(key, (&jose.SignerOptions{}).WithType("JWT"))
	if err != nil {
		op.t.Error(err)
		return ""
	}
	payload, _ := json.Marshal(claims)
	jws, err := signer.Sign(payload)
	if err != nil {
		op.t.Error(err)
		return ""
	}
	raw, _ := jws.CompactSerialize()
	return raw
}

func (op *fakeOP) handleUserInfo(w http.ResponseWriter, r *http.Request) {
	op.mu.Lock()
	defer op.mu.Unlock()
	g, ok := op.tokens[strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")]
	if !ok {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	info := map[string]any{"sub": g.sub, "preferred_username": g.username, "groups": g.groups}
	if op.userinfo != nil {
		op.userinfo(info)
	}
	writeJSON(w, http.StatusOK, info)
}

func oidcConfig(op *fakeOP, mode string) Config {
	return Config{
		PublicURL: "https://push.example.com",
		LoginMode: mode,
		OIDC: &OIDCConfig{
			Issuer:        op.issuer(),
			ClientID:      testClientID,
			ClientSecret:  testClientSecret,
			AllowedGroups: []string{"selfpush"},
			AdminGroups:   []string{"selfpush-admins"},
		},
	}
}

// oidcFixture starts a server for op that shares the fixture clock.
func oidcFixture(t *testing.T, dir, mode string) (*authFixture, *fakeOP) {
	t.Helper()
	var f *authFixture
	op := newFakeOP(t, func() time.Time { return f.clock })
	f, err := newConfigFixture(t, dir, oidcConfig(op, mode))
	if err != nil {
		t.Fatal(err)
	}
	return f, op
}

// authRequest is a started sign-in: the provider redirect and its cookie.
type authRequest struct {
	params url.Values
	cookie string
}

func (f *authFixture) startOIDC(path, session string, headers ...string) authRequest {
	f.t.Helper()
	w := f.do("GET", path, nil, session, headers...)
	if w.Code != http.StatusSeeOther {
		f.t.Fatalf("GET %s = %d %s", path, w.Code, w.Body)
	}
	return f.authRequestFrom(w)
}

// authRequestFrom checks a redirect to the provider and returns it.
func (f *authFixture) authRequestFrom(w *httptest.ResponseRecorder) authRequest {
	f.t.Helper()
	loc, err := url.Parse(w.Header().Get("Location"))
	if err != nil {
		f.t.Fatal(err)
	}
	q := loc.Query()
	want := map[string]string{
		"client_id": testClientID, "response_type": "code", "redirect_uri": "https://push.example.com/auth/oidc/callback",
		"scope": "openid profile groups", "code_challenge_method": "S256",
	}
	for k, v := range want {
		if q.Get(k) != v {
			f.t.Fatalf("authorization %s = %q, want %q", k, q.Get(k), v)
		}
	}
	if q.Get("state") == "" || q.Get("nonce") == "" || q.Get("code_challenge") == "" || !strings.HasSuffix(loc.Path, "/authorize") {
		f.t.Fatalf("incomplete authorization request %s", loc)
	}
	var cookie string
	for _, c := range w.Result().Cookies() {
		if c.Name == "__Host-selfpush_oidc" && c.HttpOnly && c.Secure && c.SameSite == http.SameSiteLaxMode && c.Path == "/" {
			cookie = c.Value
		}
	}
	if cookie == "" {
		f.t.Fatal("transaction cookie missing")
	}
	return authRequest{params: q, cookie: cookie}
}

// approve has the provider authorize ar for the user and returns the
// callback query.
func (op *fakeOP) approve(ar authRequest, sub, username string, groups ...string) url.Values {
	code := op.grant(opGrant{
		sub: sub, username: username, groups: groups,
		nonce: ar.params.Get("nonce"), challenge: ar.params.Get("code_challenge"), redirect: ar.params.Get("redirect_uri"),
	})
	return url.Values{"code": {code}, "state": {ar.params.Get("state")}, "iss": {op.issuer()}}
}

func (f *authFixture) callback(cookie string, q url.Values, session string) *httptest.ResponseRecorder {
	f.t.Helper()
	var headers []string
	if cookie != "" {
		headers = []string{"Cookie", "__Host-selfpush_oidc=" + cookie}
	}
	return f.do("GET", oidcCallbackPath+"?"+q.Encode(), nil, session, headers...)
}

func (f *authFixture) oidcLogin(op *fakeOP, sub, username string, groups ...string) (*httptest.ResponseRecorder, string) {
	f.t.Helper()
	ar := f.startOIDC("/auth/oidc/login", "")
	w := f.callback(ar.cookie, op.approve(ar, sub, username, groups...), "")
	if c := f.sessionCookie(w); c != nil {
		return w, c.Value
	}
	return w, ""
}

type meResponse struct {
	Username string `json:"username"`
	IsAdmin  bool   `json:"is_admin"`
}

func (f *authFixture) whoami(session string) meResponse {
	f.t.Helper()
	w := f.api("GET", "/api/v1/me", nil, session, "")
	if w.Code != http.StatusOK {
		f.t.Fatalf("me = %d", w.Code)
	}
	return decode[meResponse](f.t, w)
}

func (f *authFixture) count(table string) int {
	f.t.Helper()
	var n int
	if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM " + table).Scan(&n); err != nil {
		f.t.Fatal(err)
	}
	return n
}

func TestOIDCSignIn(t *testing.T) {
	f, op := oidcFixture(t, t.TempDir(), LoginOIDC)
	if f.setupCode() != "" {
		t.Fatal("OIDC mode must not issue setup codes")
	}
	page := f.do("GET", "/login", nil, "").Body.String()
	if !strings.Contains(page, `href="/auth/oidc/login"`) || strings.Contains(page, `action="/login"`) {
		t.Fatalf("login page must offer only Authelia:\n%s", page)
	}
	for _, path := range []string{"/login", "/setup"} {
		if w := f.do("POST", path, url.Values{"username": {"alice"}, "password": {goodPassword}}, ""); w.Code == http.StatusSeeOther || f.sessionCookie(w) != nil {
			t.Fatalf("POST %s = %d; password sign-in must not exist in OIDC mode", path, w.Code)
		}
	}
	if w := f.do("GET", "/auth/oidc/link", nil, ""); w.Code != http.StatusNotFound {
		t.Fatalf("link in OIDC mode = %d", w.Code)
	}

	ar := f.startOIDC("/auth/oidc/login", "")
	q := op.approve(ar, "sub-alice", "Alice", "selfpush", "selfpush-admins")
	w := f.callback(ar.cookie, q, "")
	if w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/" {
		t.Fatalf("callback = %d %s", w.Code, w.Body)
	}
	cleared := false
	for _, c := range w.Result().Cookies() {
		cleared = cleared || (c.Name == "__Host-selfpush_oidc" && c.MaxAge < 0)
	}
	if !cleared {
		t.Fatal("callback must clear the transaction cookie")
	}
	session := f.sessionCookie(w).Value
	if me := f.whoami(session); me.Username != "alice" || !me.IsAdmin {
		t.Fatalf("me = %+v", me)
	}
	if strings.Contains(f.logs.String(), q.Get("code")) {
		t.Fatal("authorization code must not be logged")
	}
	if replay := f.callback(ar.cookie, q, ""); replay.Code != http.StatusBadRequest || f.sessionCookie(replay) != nil {
		t.Fatalf("replayed callback = %d", replay.Code)
	}
	if w := f.do("GET", "/auth/oidc/login", nil, session); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/" {
		t.Fatalf("signed-in login start = %d %s", w.Code, w.Header().Get("Location"))
	}

	// Devices work as for password accounts.
	phone := f.enroll(session, "Phone")

	// The subject identifies the account; a renamed Authelia user and a
	// removed admin group keep the account but drop admin rights.
	_, again := f.oidcLogin(op, "sub-alice", "alice-renamed", "selfpush")
	if me := f.whoami(again); me.Username != "alice" || me.IsAdmin {
		t.Fatalf("second login me = %+v", me)
	}
	if f.count("users") != 1 {
		t.Fatal("repeat sign-in must not create accounts")
	}
	if me := decode[meResponse](t, f.api("GET", "/api/v1/me", nil, "", phone.Token)); me.Username != "alice" {
		t.Fatalf("device token me = %+v", me)
	}

	// A new identity with a taken name gets a free one, and no admin rights.
	_, bob := f.oidcLogin(op, "sub-bob", "alice", "selfpush")
	if me := f.whoami(bob); me.Username != "alice-2" || me.IsAdmin {
		t.Fatalf("colliding login me = %+v", me)
	}

	if w := f.do("POST", "/logout", nil, again); w.Code != http.StatusSeeOther || f.me(again) != http.StatusUnauthorized {
		t.Fatalf("logout = %d", w.Code)
	}
}

func TestOIDCRejectsInvalidResponses(t *testing.T) {
	for name, tc := range map[string]struct {
		op     func(op *fakeOP)
		query  func(q url.Values)
		groups []string
		cookie string
		status int
	}{
		"not admitted":       {groups: []string{"other"}, status: http.StatusForbidden},
		"no groups":          {groups: []string{}, status: http.StatusForbidden},
		"wrong state":        {query: func(q url.Values) { q.Set("state", "forged") }, status: http.StatusBadRequest},
		"missing state":      {query: func(q url.Values) { q.Del("state") }, status: http.StatusBadRequest},
		"missing cookie":     {cookie: "none", status: http.StatusBadRequest},
		"foreign cookie":     {cookie: "forged", status: http.StatusBadRequest},
		"issuer parameter":   {query: func(q url.Values) { q.Set("iss", "https://evil.example") }, status: http.StatusBadRequest},
		"provider error":     {query: func(q url.Values) { q.Del("code"); q.Set("error", "access_denied") }, status: http.StatusBadRequest},
		"missing code":       {query: func(q url.Values) { q.Del("code") }, status: http.StatusBadRequest},
		"wrong code":         {query: func(q url.Values) { q.Set("code", "forged") }, status: http.StatusBadRequest},
		"issuer claim":       {op: claim("iss", "https://evil.example"), status: http.StatusBadRequest},
		"audience":           {op: claim("aud", "other-client"), status: http.StatusBadRequest},
		"expired":            {op: claim("exp", time.Unix(1_800_000_000, 0).Add(-time.Hour).Unix()), status: http.StatusBadRequest},
		"nonce":              {op: claim("nonce", "forged"), status: http.StatusBadRequest},
		"access token hash":  {op: claim("at_hash", "AAAAAAAAAAAAAAAAAAAAAA"), status: http.StatusBadRequest},
		"unknown key":        {op: func(op *fakeOP) { op.signKey = op.newKey() }, status: http.StatusBadRequest},
		"client secret HMAC": {op: func(op *fakeOP) { op.hmac = true }, status: http.StatusBadRequest},
		"userinfo subject": {op: func(op *fakeOP) {
			op.userinfo = func(info map[string]any) { info["sub"] = "sub-mallory" }
		}, status: http.StatusBadRequest},
	} {
		t.Run(name, func(t *testing.T) {
			f, op := oidcFixture(t, t.TempDir(), LoginOIDC)
			ar := f.startOIDC("/auth/oidc/login", "")
			if tc.op != nil {
				op.set(tc.op)
			}
			groups := tc.groups
			if groups == nil {
				groups = []string{"selfpush"}
			}
			q := op.approve(ar, "sub-alice", "alice", groups...)
			if tc.query != nil {
				tc.query(q)
			}
			cookie := ar.cookie
			switch tc.cookie {
			case "none":
				cookie = ""
			case "forged":
				cookie = rand.Text()
			}
			w := f.callback(cookie, q, "")
			if w.Code != tc.status || f.sessionCookie(w) != nil {
				t.Fatalf("callback = %d, want %d without a session\n%s", w.Code, tc.status, w.Body)
			}
			if f.count("users") != 0 || f.count("identities") != 0 {
				t.Fatal("rejected sign-in must not create accounts")
			}
			if strings.Contains(f.logs.String(), q.Get("code")) && q.Get("code") != "" {
				t.Fatal("authorization code must not be logged")
			}
		})
	}
}

func claim(key string, value any) func(op *fakeOP) {
	return func(op *fakeOP) {
		op.claims = func(c map[string]any) { c[key] = value }
	}
}

func TestOIDCKeyRotation(t *testing.T) {
	f, op := oidcFixture(t, t.TempDir(), LoginOIDC)
	if _, session := f.oidcLogin(op, "sub-alice", "alice", "selfpush"); session == "" {
		t.Fatal("first sign-in failed")
	}
	op.set(func(op *fakeOP) {
		op.signKey = op.newKey()
		op.published = []jose.JSONWebKey{op.signKey.Public()}
	})
	if w, session := f.oidcLogin(op, "sub-alice", "alice", "selfpush"); session == "" {
		t.Fatalf("sign-in after key rotation = %d %s", w.Code, w.Body)
	}
}

func TestOIDCProviderOutage(t *testing.T) {
	f, op := oidcFixture(t, t.TempDir(), LoginOIDC)
	op.set(func(op *fakeOP) { op.down = true })
	f.auth.CheckOIDCProvider(t.Context())
	if !strings.Contains(f.logs.String(), "OIDC provider unavailable") {
		t.Fatal("startup check must log an unreachable provider")
	}
	if w := f.do("GET", "/auth/oidc/login", nil, ""); w.Code != http.StatusServiceUnavailable || !strings.Contains(w.Body.String(), "unreachable") {
		t.Fatalf("login start while down = %d", w.Code)
	}
	if w, _ := f.login("alice", goodPassword, ""); w.Code == http.StatusSeeOther {
		t.Fatal("password sign-in must not be a fallback")
	}

	// Discovery failures are not cached.
	op.set(func(op *fakeOP) { op.down = false })
	ar := f.startOIDC("/auth/oidc/login", "")
	q := op.approve(ar, "sub-alice", "alice", "selfpush")
	op.srv.Close()
	if w := f.callback(ar.cookie, q, ""); w.Code != http.StatusServiceUnavailable || f.sessionCookie(w) != nil {
		t.Fatalf("callback while unreachable = %d", w.Code)
	}
}

func TestOIDCIgnoresProxyIdentityHeaders(t *testing.T) {
	f, _ := oidcFixture(t, t.TempDir(), LoginOIDC)
	headers := []string{"Remote-User", "alice", "Remote-Groups", "selfpush-admins", "X-Forwarded-User", "alice"}
	if w := f.do("GET", "/api/v1/me", nil, "", headers...); w.Code != http.StatusUnauthorized {
		t.Fatalf("me with proxy headers = %d", w.Code)
	}
	if strings.Contains(f.do("GET", "/", nil, "", headers...).Body.String(), "Signed in as") {
		t.Fatal("proxy headers must not sign anyone in")
	}
}

func TestOIDCLinkThenSwitchModes(t *testing.T) {
	dir := t.TempDir()
	f, op := oidcFixture(t, dir, LoginLocal)
	if w := f.do("GET", "/auth/oidc/login", nil, ""); w.Code != http.StatusNotFound {
		t.Fatalf("OIDC sign-in in local mode = %d", w.Code)
	}
	session := f.signIn("mehyar")
	phone := f.enroll(session, "Phone")
	if page := f.do("GET", "/inbox", nil, session).Body.String(); !strings.Contains(page, `href="/auth/oidc/link"`) {
		t.Fatalf("the account menu must offer linking:\n%s", page)
	}
	if w := f.do("GET", "/auth/oidc/link", nil, ""); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/login" {
		t.Fatalf("signed-out link = %d", w.Code)
	}
	if w := f.do("GET", "/auth/oidc/link", nil, session, "Sec-Fetch-Site", "cross-site"); w.Code != http.StatusForbidden {
		t.Fatalf("cross-site link = %d", w.Code)
	}

	// An identity outside the allowed groups cannot be linked.
	ar := f.startOIDC("/auth/oidc/link", session, "Sec-Fetch-Site", "same-origin")
	if w := f.callback(ar.cookie, op.approve(ar, "sub-mehyar", "mehyar", "other"), session); w.Code != http.StatusForbidden {
		t.Fatalf("unadmitted link = %d", w.Code)
	}

	// The callback must arrive in the session that started the link.
	other := f.signIn("other")
	ar = f.startOIDC("/auth/oidc/link", session)
	if w := f.callback(ar.cookie, op.approve(ar, "sub-mehyar", "mehyar", "selfpush"), other); w.Code != http.StatusForbidden {
		t.Fatalf("link finished in another session = %d", w.Code)
	}
	if f.count("identities") != 0 {
		t.Fatal("rejected links must not store identities")
	}

	ar = f.startOIDC("/auth/oidc/link", session)
	w := f.callback(ar.cookie, op.approve(ar, "sub-mehyar", "mehyar", "selfpush"), session)
	if w.Code != http.StatusSeeOther || f.sessionCookie(w) != nil || f.me(session) != http.StatusOK {
		t.Fatalf("link = %d; it must keep the current session", w.Code)
	}
	if page := f.do("GET", "/inbox", nil, session).Body.String(); !strings.Contains(page, "Authelia linked") {
		t.Fatalf("the top bar must show the linked identity:\n%s", page)
	}

	for name, tc := range map[string]struct{ session, sub string }{
		"identity owned by another account":  {other, "sub-mehyar"},
		"account linked to another identity": {session, "sub-second"},
	} {
		ar := f.startOIDC("/auth/oidc/link", tc.session)
		if w := f.callback(ar.cookie, op.approve(ar, tc.sub, "x", "selfpush"), tc.session); w.Code != http.StatusConflict {
			t.Fatalf("%s = %d", name, w.Code)
		}
	}

	// After switching to OIDC mode, the linked identity reaches the same
	// account and its devices, and passwords no longer sign in.
	o, err := newConfigFixture(t, dir, oidcConfig(op, LoginOIDC))
	if err != nil {
		t.Fatal(err)
	}
	o.clock = f.clock
	_, oidcSession := o.oidcLogin(op, "sub-mehyar", "someone-else", "selfpush", "selfpush-admins")
	if me := o.whoami(oidcSession); me.Username != "mehyar" || !me.IsAdmin {
		t.Fatalf("linked sign-in me = %+v", me)
	}
	if list := decode[struct{ Devices []deviceJSON }](t, o.api("GET", "/api/v1/devices", nil, oidcSession, "")); len(list.Devices) != 1 || list.Devices[0].ID != phone.Device.ID {
		t.Fatalf("devices after switching = %+v", list.Devices)
	}
	if w, _ := o.login("mehyar", goodPassword, ""); w.Code == http.StatusSeeOther {
		t.Fatal("password sign-in must not work in OIDC mode")
	}
	_, created := o.oidcLogin(op, "sub-new", "newcomer", "selfpush")
	if created == "" {
		t.Fatal("new OIDC account was not created")
	}

	// Back in local mode, an account created by OIDC has no password.
	l, err := newConfigFixture(t, dir, oidcConfig(op, LoginLocal))
	if err != nil {
		t.Fatal(err)
	}
	for _, password := range []string{"", goodPassword} {
		if w, token := l.login("newcomer", password, ""); w.Code != http.StatusUnauthorized || token != "" {
			t.Fatalf("password sign-in for OIDC account = %d", w.Code)
		}
	}
	if l.count("users") != 3 {
		t.Fatalf("users = %d", l.count("users"))
	}
}

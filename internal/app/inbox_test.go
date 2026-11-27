package app

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"
)

type pushList struct {
	Pushes  []pushJSON `json:"pushes"`
	Cursor  int64      `json:"cursor"`
	HasMore bool       `json:"has_more"`
}

type eventPage struct {
	Events  []eventJSON `json:"events"`
	Cursor  int64       `json:"cursor"`
	HasMore bool        `json:"has_more"`
}

func note(body string, devices ...string) map[string]any {
	n := map[string]any{"type": "note", "title": "Title", "body": body}
	if len(devices) == 0 {
		n["all_devices"] = true
	} else {
		n["device_ids"] = devices
	}
	return n
}

func (f *authFixture) send(session, bearer, key string, body any) *httptest.ResponseRecorder {
	f.t.Helper()
	return f.api("POST", "/api/v1/pushes", body, session, bearer, "Idempotency-Key", key)
}

func (f *authFixture) mustSend(session, bearer, key string, body any) pushJSON {
	f.t.Helper()
	w := f.send(session, bearer, key, body)
	if w.Code != http.StatusCreated {
		f.t.Fatalf("send = %d %s", w.Code, w.Body)
	}
	return decode[pushJSON](f.t, w)
}

func (f *authFixture) registerPush(token, deviceID, endpoint string) {
	f.t.Helper()
	w := f.api("PUT", "/api/v1/devices/"+deviceID+"/push-endpoint", map[string]string{"endpoint": endpoint}, "", token)
	if w.Code != http.StatusNoContent {
		f.t.Fatalf("register push = %d %s", w.Code, w.Body)
	}
}

func (f *authFixture) events(session, bearer string, cursor int64) *httptest.ResponseRecorder {
	f.t.Helper()
	return f.api("GET", fmt.Sprintf("/api/v1/events?cursor=%d", cursor), nil, session, bearer)
}

func recipientState(p pushJSON, deviceID string) recipientJSON {
	for _, r := range p.Recipients {
		if r.DeviceID == deviceID {
			return r
		}
	}
	return recipientJSON{State: "missing"}
}

func TestNormalizeNote(t *testing.T) {
	in, problem := normalizeNote(noteInput{Title: " a\tb\u200b\n c ", Body: "x\r\ny\rz\x00", DeviceIDs: []string{"b", "a", "b"}})
	if problem != "" || in.Title != "a b c" || in.Body != "x\ny\nz" || strings.Join(in.DeviceIDs, ",") != "a,b" {
		t.Fatalf("normalized = %+v %q", in, problem)
	}
	for _, bad := range []noteInput{
		{Body: " \n ", AllDevices: true},
		{Body: strings.Repeat("é", maxNoteBodyLen+1), AllDevices: true},
		{Title: strings.Repeat("t", maxNoteTitleLen+1), Body: "x", AllDevices: true},
		{Body: "x"},
		{Body: "x", AllDevices: true, DeviceIDs: []string{"a"}},
		{Body: "\xff", AllDevices: true},
	} {
		if _, problem := normalizeNote(bad); problem == "" {
			t.Fatalf("accepted %+v", bad)
		}
	}
	if _, problem := normalizeNote(noteInput{Body: strings.Repeat("é", maxNoteBodyLen), AllDevices: true}); problem != "" {
		t.Fatalf("limit counts characters, not bytes: %s", problem)
	}
}

func TestSendNote(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice, bob := f.signIn("alice"), f.signIn("bob")
	phone, tablet := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet")
	bobs := f.enroll(bob, "Bob phone")
	f.registerPush(phone.Token, phone.Device.ID, "https://push.example.net/up/abc")

	w := f.send(alice, "", "k1", note("hello"))
	if w.Code != http.StatusCreated {
		t.Fatalf("send = %d %s", w.Code, w.Body)
	}
	push := decode[pushJSON](t, w)
	if w.Header().Get("Location") != "/api/v1/pushes/"+push.ID || push.Sender.Kind != "web" || push.Sender.DeviceID != "" ||
		push.Title != "Title" || push.Body != "hello" || len(push.Recipients) != 2 {
		t.Fatalf("push = %s", w.Body)
	}
	if r := recipientState(push, phone.Device.ID); r.State != deliveryPending || r.SentAt != nil {
		t.Fatalf("registered recipient = %+v", r)
	}
	if r := recipientState(push, tablet.Device.ID); r.State != deliveryNoEndpoint {
		t.Fatalf("unregistered recipient = %+v", r)
	}

	w = f.send(alice, "", "k1", note("hello"))
	if w.Code != http.StatusOK || w.Header().Get("Idempotent-Replayed") != "true" || decode[pushJSON](t, w).ID != push.ID {
		t.Fatalf("replay = %d %s", w.Code, w.Body)
	}
	if w := f.send(alice, "", "k1", note("changed")); w.Code != http.StatusUnprocessableEntity || errorCode(t, w) != "IDEMPOTENCY_KEY_REUSED" {
		t.Fatalf("changed payload = %d %s", w.Code, w.Body)
	}
	// Keys are per account.
	if w := f.send(bob, "", "k1", note("hello")); w.Code != http.StatusCreated {
		t.Fatalf("other account key = %d %s", w.Code, w.Body)
	}

	for name, tc := range map[string]struct {
		key  string
		body any
		code string
	}{
		"no key":        {"", note("x"), "IDEMPOTENCY_KEY_REQUIRED"},
		"bad key":       {"has space", note("x"), "IDEMPOTENCY_KEY_REQUIRED"},
		"wrong type":    {"k2", map[string]any{"type": "link", "body": "x", "all_devices": true}, "INVALID_REQUEST"},
		"empty":         {"k2", note(" "), "INVALID_REQUEST"},
		"no recipients": {"k2", map[string]any{"type": "note", "body": "x"}, "INVALID_REQUEST"},
		"not json":      {"k2", "text", "INVALID_REQUEST"},
	} {
		if w := f.send(alice, "", tc.key, tc.body); w.Code != http.StatusBadRequest || errorCode(t, w) != tc.code {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}

	pushes, recipients := f.count("pushes"), f.count("push_recipients")
	if w := f.send(alice, "", "k3", note("x", phone.Device.ID, bobs.Device.ID)); w.Code != http.StatusBadRequest || errorCode(t, w) != "INVALID_RECIPIENT" {
		t.Fatalf("foreign recipient = %d %s", w.Code, w.Body)
	}
	if f.count("pushes") != pushes || f.count("push_recipients") != recipients {
		t.Fatal("a rejected note must not leave rows behind")
	}
	if w := f.api("DELETE", "/api/v1/devices/"+tablet.Device.ID, nil, alice, ""); w.Code != http.StatusNoContent {
		t.Fatalf("revoke = %d", w.Code)
	}
	if w := f.send(alice, "", "k3", note("x", tablet.Device.ID)); w.Code != http.StatusBadRequest || errorCode(t, w) != "INVALID_RECIPIENT" {
		t.Fatalf("revoked recipient = %d %s", w.Code, w.Body)
	}
	if p := f.mustSend(alice, "", "k4", note("x")); len(p.Recipients) != 1 || p.Recipients[0].DeviceID != phone.Device.ID {
		t.Fatalf("all devices must skip revoked ones: %+v", p.Recipients)
	}
	if w := f.send("", "", "k5", note("x")); w.Code != http.StatusUnauthorized {
		t.Fatalf("anonymous send = %d", w.Code)
	}
}

func TestSendNoteRateLimit(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	for i := range 30 {
		f.mustSend(alice, "", fmt.Sprint("k", i), note("x"))
	}
	w := f.send(alice, "", "k-last", note("x"))
	if w.Code != http.StatusTooManyRequests || errorCode(t, w) != "RATE_LIMITED" || w.Header().Get("Retry-After") == "" {
		t.Fatalf("burst = %d %s", w.Code, w.Body)
	}
	f.clock = f.clock.Add(2 * time.Second)
	f.mustSend(alice, "", "k-last", note("x"))
}

func TestConcurrentDuplicateSendsCreateOnePush(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	f.enroll(alice, "Phone")
	var wg sync.WaitGroup
	ids := make([]string, 8)
	for i := range ids {
		wg.Go(func() {
			w := f.send(alice, "", "same", note("once"))
			if w.Code == http.StatusCreated || w.Code == http.StatusOK {
				var p pushJSON
				json.Unmarshal(w.Body.Bytes(), &p)
				ids[i] = p.ID
			}
		})
	}
	wg.Wait()
	for _, id := range ids {
		if id == "" || id != ids[0] {
			t.Fatalf("ids = %v", ids)
		}
	}
	if f.count("pushes") != 1 || f.count("push_recipients") != 1 {
		t.Fatalf("pushes = %d", f.count("pushes"))
	}
}

func TestPushVisibilityAndFetch(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice, bob := f.signIn("alice"), f.signIn("bob")
	phone, tablet, laptop := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet"), f.enroll(alice, "Laptop")
	bobs := f.enroll(bob, "Bob phone")

	push := f.mustSend("", phone.Token, "k1", note("from phone", tablet.Device.ID))
	if push.Sender.Kind != "device" || push.Sender.DeviceID != phone.Device.ID || push.Sender.DeviceName != "Phone" {
		t.Fatalf("sender = %+v", push.Sender)
	}
	path := "/api/v1/pushes/" + push.ID
	for name, w := range map[string]*httptest.ResponseRecorder{
		"other device":  f.api("GET", path, nil, "", laptop.Token),
		"other account": f.api("GET", path, nil, bob, ""),
		"other's phone": f.api("GET", path, nil, "", bobs.Token),
		"unknown":       f.api("GET", "/api/v1/pushes/missing", nil, alice, ""),
	} {
		if w.Code != http.StatusNotFound || errorCode(t, w) != "NOT_FOUND" {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	if list := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, "", laptop.Token)); len(list.Pushes) != 0 {
		t.Fatalf("laptop sees %+v", list.Pushes)
	}
	if list := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, "", phone.Token)); len(list.Pushes) != 1 {
		t.Fatal("the sender device must see its note")
	}
	before := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, alice, ""))
	if len(before.Pushes) != 1 || before.Pushes[0].Recipients[0].FetchedAt != nil {
		t.Fatalf("web list = %+v", before)
	}

	// Reading as the web or as the sender does not mark the note received.
	f.api("GET", path, nil, alice, "")
	f.api("GET", path, nil, "", phone.Token)
	if p := decode[pushJSON](t, f.api("GET", path, nil, alice, "")); p.Recipients[0].FetchedAt != nil {
		t.Fatal("only the recipient's fetch counts")
	}
	f.clock = f.clock.Add(time.Minute)
	w := f.api("GET", path, nil, "", tablet.Token)
	if w.Code != http.StatusOK {
		t.Fatalf("recipient fetch = %d %s", w.Code, w.Body)
	}
	got := decode[pushJSON](t, w)
	if got.Body != "from phone" || got.Recipients[0].FetchedAt == nil || !got.Recipients[0].FetchedAt.Equal(f.clock) {
		t.Fatalf("fetched = %+v", got.Recipients)
	}
	page := decode[eventPage](t, f.events(alice, "", before.Cursor))
	if len(page.Events) != 1 || page.Events[0].Type != eventPushUpdated || page.Events[0].Push.Recipients[0].FetchedAt == nil {
		t.Fatalf("events = %+v", page)
	}
	// A second fetch keeps the first time and adds no event.
	f.clock = f.clock.Add(time.Minute)
	f.api("GET", path, nil, "", tablet.Token)
	if again := decode[eventPage](t, f.events(alice, "", page.Cursor)); len(again.Events) != 0 {
		t.Fatalf("repeat fetch events = %+v", again.Events)
	}
	if page := decode[eventPage](t, f.events("", laptop.Token, before.Cursor)); len(page.Events) != 0 {
		t.Fatal("devices only see events of their own notes")
	}
	if page := decode[eventPage](t, f.events(bob, "", 0)); len(page.Events) != 0 {
		t.Fatalf("bob sees %+v", page.Events)
	}

	// Removing the sender keeps the note, attributed to a removed device.
	if _, err := f.auth.db.Exec("DELETE FROM devices WHERE id = ?", phone.Device.ID); err != nil {
		t.Fatal(err)
	}
	if p := decode[pushJSON](t, f.api("GET", path, nil, alice, "")); p.Sender.Kind != "device" || p.Sender.DeviceID != "" {
		t.Fatalf("removed sender = %+v", p.Sender)
	}
	if w := f.do("GET", "/inbox", nil, alice); !strings.Contains(w.Body.String(), "from a removed device") {
		t.Fatal("inbox must show removed senders")
	}
}

func TestPushListPaging(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	for i := range 5 {
		f.mustSend(alice, "", fmt.Sprint("k", i), note(fmt.Sprint("n", i)))
	}
	first := decode[pushList](t, f.api("GET", "/api/v1/pushes?limit=3", nil, alice, ""))
	if len(first.Pushes) != 3 || !first.HasMore || first.Pushes[0].Body != "n4" {
		t.Fatalf("first page = %+v", first)
	}
	next := decode[pushList](t, f.api("GET", "/api/v1/pushes?limit=3&before="+first.Pushes[2].ID, nil, alice, ""))
	if len(next.Pushes) != 2 || next.HasMore || next.Pushes[0].Body != "n1" {
		t.Fatalf("second page = %+v", next)
	}
	for _, q := range []string{"limit=0", "limit=101", "limit=x", "before=missing"} {
		if w := f.api("GET", "/api/v1/pushes?"+q, nil, alice, ""); w.Code != http.StatusBadRequest {
			t.Fatalf("%s = %d", q, w.Code)
		}
	}
}

func TestEventCatchUpAndExpiry(t *testing.T) {
	dir := t.TempDir()
	f := mustFixture(t, dir, "")
	alice := f.signIn("alice")
	start := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, alice, ""))
	push := f.mustSend(alice, "", "k1", note("first"))

	// Catch-up survives a restart.
	g := mustFixture(t, dir, "")
	page := decode[eventPage](t, g.events(alice, "", start.Cursor))
	if len(page.Events) != 1 || page.Events[0].Type != eventPushCreated || page.Events[0].Push.ID != push.ID || page.HasMore {
		t.Fatalf("events = %+v", page)
	}
	if again := decode[eventPage](t, g.events(alice, "", page.Cursor)); len(again.Events) != 0 || again.Cursor != page.Cursor {
		t.Fatalf("caught up = %+v", again)
	}
	for _, q := range []string{"", "?cursor=x", "?cursor=-1"} {
		if w := f.api("GET", "/api/v1/events"+q, nil, alice, ""); w.Code != http.StatusBadRequest {
			t.Fatalf("events%s = %d", q, w.Code)
		}
	}
	if w := f.events(alice, "", page.Cursor+1); w.Code != http.StatusGone || errorCode(t, w) != "CURSOR_EXPIRED" {
		t.Fatalf("future cursor = %d %s", w.Code, w.Body)
	}

	// Pages are bounded, and the cursor moves through them.
	for i := range 3 {
		f.mustSend(alice, "", fmt.Sprint("p", i), note("x"))
	}
	p := &principal{user: &User{ID: "alice-id"}}
	events, next, more, err := f.auth.eventsSince(context.Background(), p, page.Cursor, 2)
	if err != nil || len(events) != 2 || !more || next != events[1].Seq {
		t.Fatalf("first page = %d %d %v %v", len(events), next, more, err)
	}
	if events, _, more, err := f.auth.eventsSince(context.Background(), p, next, 2); err != nil || len(events) != 1 || more {
		t.Fatalf("last page = %d %v %v", len(events), more, err)
	}

	f.clock = f.clock.Add(eventRetention + time.Hour)
	if err := f.auth.pruneInbox(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, alice = f.login("alice", goodPassword, ""); alice == "" {
		t.Fatal("sign-in failed")
	}
	if w := f.events(alice, "", start.Cursor); w.Code != http.StatusGone || errorCode(t, w) != "CURSOR_EXPIRED" {
		t.Fatalf("pruned cursor = %d %s", w.Code, w.Body)
	}
	fresh := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, alice, ""))
	if len(fresh.Pushes) != 4 {
		t.Fatalf("pruning events must keep notes: %d", len(fresh.Pushes))
	}
	if w := f.events(alice, "", fresh.Cursor); w.Code != http.StatusOK {
		t.Fatalf("fresh cursor = %d %s", w.Code, w.Body)
	}
	// Expired idempotency keys can be used again.
	if w := f.send(alice, "", "k1", note("new content")); w.Code != http.StatusCreated {
		t.Fatalf("expired key = %d %s", w.Code, w.Body)
	}
}

func (f *authFixture) openLive(srv *httptest.Server, session, bearer string) <-chan string {
	t := f.t
	t.Helper()
	req, err := http.NewRequestWithContext(t.Context(), "GET", srv.URL+"/api/v1/live", nil)
	if err != nil {
		t.Fatal(err)
	}
	if session != "" {
		req.AddCookie(&http.Cookie{Name: f.auth.cookieName, Value: session})
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := srv.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusOK || resp.Header.Get("Content-Type") != "text/event-stream" {
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		t.Fatalf("live = %d %s", resp.StatusCode, body)
	}
	lines := make(chan string, 64)
	go func() {
		defer close(lines)
		defer resp.Body.Close()
		s := bufio.NewScanner(resp.Body)
		for s.Scan() {
			if s.Text() != "" {
				lines <- s.Text()
			}
		}
	}()
	waitLine(t, lines, ": connected")
	return lines
}

func waitLine(t *testing.T, lines <-chan string, want string) {
	t.Helper()
	timeout := time.After(5 * time.Second)
	for {
		select {
		case line, ok := <-lines:
			if !ok {
				t.Fatalf("stream closed before %q", want)
			}
			if line == want {
				return
			}
		case <-timeout:
			t.Fatalf("no %q", want)
		}
	}
}

func waitClosed(t *testing.T, lines <-chan string) {
	t.Helper()
	timeout := time.After(5 * time.Second)
	for {
		select {
		case _, ok := <-lines:
			if !ok {
				return
			}
		case <-timeout:
			t.Fatal("stream stayed open")
		}
	}
}

func TestLiveStream(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	srv := httptest.NewServer(f.handler)
	t.Cleanup(srv.Close)
	alice, bob := f.signIn("alice"), f.signIn("bob")
	phone, tablet := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet")
	f.registerPush(tablet.Token, tablet.Device.ID, "https://push.example.net/up/t")

	web := f.openLive(srv, alice, "")
	device := f.openLive(srv, "", tablet.Token)
	bobs := f.openLive(srv, bob, "")
	f.mustSend("", phone.Token, "k1", note("hi", tablet.Device.ID))
	waitLine(t, web, "event: changed")
	waitLine(t, device, "event: changed")
	select {
	case line := <-bobs:
		t.Fatalf("other account got %q", line)
	case <-time.After(100 * time.Millisecond):
	}

	if w := f.api("DELETE", "/api/v1/devices/"+tablet.Device.ID, nil, alice, ""); w.Code != http.StatusNoContent {
		t.Fatalf("revoke = %d", w.Code)
	}
	waitClosed(t, device)
	waitLine(t, web, "event: changed")
	if w := f.do("POST", "/logout", nil, alice); w.Code != http.StatusSeeOther {
		t.Fatalf("logout = %d", w.Code)
	}
	waitClosed(t, web)

	if w := f.api("GET", "/api/v1/live", nil, "", ""); w.Code != http.StatusUnauthorized {
		t.Fatalf("anonymous live = %d", w.Code)
	}
	for range maxLivePerUser - 1 {
		f.openLive(srv, bob, "")
	}
	if w := f.api("GET", "/api/v1/live", nil, bob, ""); w.Code != http.StatusTooManyRequests || errorCode(t, w) != "TOO_MANY_STREAMS" {
		t.Fatalf("stream limit = %d %s", w.Code, w.Body)
	}
}

func TestPushEndpointRegistration(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone, tablet := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet")
	path := "/api/v1/devices/" + phone.Device.ID + "/push-endpoint"
	body := map[string]string{"endpoint": "https://push.example.net/up/abc"}
	for name, w := range map[string]*httptest.ResponseRecorder{
		"web session":  f.api("PUT", path, body, alice, ""),
		"other device": f.api("PUT", path, body, "", tablet.Token),
	} {
		if w.Code != http.StatusForbidden || errorCode(t, w) != "FORBIDDEN" {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	for _, endpoint := range []string{"http://push.example.net/up", "https://127.0.0.1/up", "https://u:p@push.example.net/up", ""} {
		w := f.api("PUT", path, map[string]string{"endpoint": endpoint}, "", phone.Token)
		if w.Code != http.StatusBadRequest || errorCode(t, w) != "INVALID_PUSH_ENDPOINT" {
			t.Fatalf("%q = %d %s", endpoint, w.Code, w.Body)
		}
	}
	registered := func() bool {
		return decode[deviceJSON](t, f.api("GET", "/api/v1/devices/"+phone.Device.ID, nil, alice, "")).PushRegistered
	}
	f.registerPush(phone.Token, phone.Device.ID, body["endpoint"])
	if !registered() || !strings.Contains(f.do("GET", "/devices", nil, alice).Body.String(), "Push registered.") {
		t.Fatal("registration not shown")
	}
	if strings.Contains(f.do("GET", "/api/v1/devices", nil, alice).Body.String(), "push.example.net") {
		t.Fatal("the endpoint is a capability and must not be listed")
	}
	if w := f.api("DELETE", path, nil, "", phone.Token); w.Code != http.StatusNoContent || registered() {
		t.Fatalf("unregister = %d", w.Code)
	}
}

func TestPushEndpointProblem(t *testing.T) {
	for _, bad := range []string{
		"http://push.example.net/up", "https://localhost/up", "https://a.localhost/up", "https://127.0.0.1/up",
		"https://10.1.2.3/up", "https://[::1]/up", "https://[fd00::1]/up", "https://169.254.169.254/up",
		"https://user@push.example.net/up", "https://push.example.net/up#x", "/up", "https://" + strings.Repeat("a", 2050),
	} {
		if pushEndpointProblem(bad, false) == "" {
			t.Errorf("accepted %s", bad)
		}
	}
	for _, good := range []string{"https://push.example.net/up?x=1", "https://ntfy.sh/upAbc", "https://8.8.8.8/up"} {
		if p := pushEndpointProblem(good, false); p != "" {
			t.Errorf("rejected %s: %s", good, p)
		}
	}
	if pushEndpointProblem("http://192.168.1.5:8080/up", true) != "" || pushEndpointProblem("ftp://192.168.1.5/up", true) == "" {
		t.Error("private mode must allow plain HTTP on the local network only")
	}
	for addr, allowed := range map[string]bool{
		"8.8.8.8:443": true, "[2606:4700::1111]:443": true, "127.0.0.1:443": false, "10.0.0.1:443": false,
		"[::1]:443": false, "[::ffff:192.168.0.1]:443": false, "100.64.0.1:443": false, "0.0.0.0:443": false,
	} {
		if (guardDial("tcp", addr, nil) == nil) != allowed {
			t.Errorf("guardDial(%s) allowed = %v", addr, !allowed)
		}
	}
	srv := httptest.NewTLSServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	defer srv.Close()
	_, err := newPushClient(false).Get(srv.URL)
	if !errors.Is(err, errBlockedAddress) {
		t.Fatalf("dial to loopback = %v", err)
	}
	if deliveryError(0, err) != errEndpointDenied {
		t.Fatalf("problem = %s", deliveryError(0, err))
	}
}

func TestOutboxDelivery(t *testing.T) {
	f, err := newConfigFixture(t, t.TempDir(), Config{PublicURL: "https://push.example.com", LoginMode: LoginLocal, PushAllowPrivateNetworks: true})
	if err != nil {
		t.Fatal(err)
	}
	var mu sync.Mutex
	status := http.StatusCreated
	var got []*http.Request
	var bodies []string
	push := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		mu.Lock()
		defer mu.Unlock()
		got, bodies = append(got, r), append(bodies, string(b))
		w.WriteHeader(status)
	}))
	defer push.Close()
	setStatus := func(s int) { mu.Lock(); status = s; mu.Unlock() }

	alice := f.signIn("alice")
	phone, tablet := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet")
	endpoint := push.URL + "/up/secret-topic"
	f.registerPush(phone.Token, phone.Device.ID, endpoint)
	ctx := context.Background()
	state := func(id string) recipientJSON {
		return recipientState(decode[pushJSON](t, f.api("GET", "/api/v1/pushes/"+id, nil, alice, "")), phone.Device.ID)
	}
	deliver := func() time.Duration {
		wait, err := f.auth.deliverDue(ctx)
		if err != nil {
			t.Fatal(err)
		}
		return wait
	}

	sent := f.mustSend(alice, "", "k1", note("secret note"))
	if wait := deliver(); wait != outboxIdle {
		t.Fatalf("idle wait = %v", wait)
	}
	if r := state(sent.ID); r.State != deliverySent || r.Attempts != 1 || r.SentAt == nil || r.LastError != nil {
		t.Fatalf("sent = %+v", r)
	}
	if r := recipientState(decode[pushJSON](t, f.api("GET", "/api/v1/pushes/"+sent.ID, nil, alice, "")), tablet.Device.ID); r.State != deliveryNoEndpoint {
		t.Fatalf("tablet = %+v", r)
	}
	mu.Lock()
	if len(got) != 1 || got[0].URL.Path != "/up/secret-topic" || got[0].Header.Get("TTL") != "86400" || got[0].Header.Get("Urgency") != "high" ||
		bodies[0] != `{"push_id":"`+sent.ID+`"}` {
		t.Fatalf("hint = %d %v %s", len(got), got[0].Header, bodies[0])
	}
	mu.Unlock()
	if deliver(); len(got) != 1 {
		t.Fatal("a sent hint must not be repeated")
	}

	setStatus(http.StatusServiceUnavailable)
	retry := f.mustSend(alice, "", "k2", note("retry"))
	if wait := deliver(); wait < 30*time.Second || wait > 34*time.Second {
		t.Fatalf("retry wait = %v", wait)
	}
	r := state(retry.ID)
	if r.State != deliveryPending || r.Attempts != 1 || r.LastError == nil || *r.LastError != "push service returned HTTP 503" {
		t.Fatalf("retry = %+v", r)
	}
	if deliver(); state(retry.ID).Attempts != 1 {
		t.Fatal("retried before the backoff")
	}
	f.clock = f.clock.Add(time.Minute)
	setStatus(http.StatusGone)
	deliver()
	r = state(retry.ID)
	if r.State != deliveryFailed || r.Attempts != 2 || *r.LastError != errEndpointGone {
		t.Fatalf("gone = %+v", r)
	}
	if decode[deviceJSON](t, f.api("GET", "/api/v1/devices/"+phone.Device.ID, nil, alice, "")).PushRegistered {
		t.Fatal("a gone endpoint must be cleared")
	}
	if strings.Contains(f.logs.String(), "secret-topic") || strings.Contains(f.logs.String(), "secret note") {
		t.Fatal("logs must not contain endpoints or note content")
	}

	// Pending hints give up after the delivery window.
	f.registerPush(phone.Token, phone.Device.ID, endpoint)
	setStatus(http.StatusInternalServerError)
	late := f.mustSend(alice, "", "k3", note("late"))
	deliver()
	f.clock = f.clock.Add(deliveryWindow)
	deliver()
	if r := state(late.ID); r.State != deliveryFailed || !strings.HasSuffix(*r.LastError, "gave up after 24 hours") {
		t.Fatalf("late = %+v", r)
	}

	// Revoked recipients are cancelled instead of sent.
	setStatus(http.StatusCreated)
	if _, alice = f.login("alice", goodPassword, ""); alice == "" {
		t.Fatal("sign-in failed")
	}
	cancelled := f.mustSend(alice, "", "k4", note("cancel", phone.Device.ID))
	if w := f.api("DELETE", "/api/v1/devices/"+phone.Device.ID, nil, alice, ""); w.Code != http.StatusNoContent {
		t.Fatalf("revoke = %d", w.Code)
	}
	before := len(got)
	deliver()
	if r := state(cancelled.ID); r.State != deliveryCancelled || len(got) != before {
		t.Fatalf("cancelled = %+v", r)
	}
}

func TestInboxPage(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	if w := f.do("GET", "/inbox", nil, ""); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/login" {
		t.Fatalf("anonymous = %d", w.Code)
	}
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone")
	w := f.do("GET", "/inbox", nil, alice)
	page := w.Body.String()
	if w.Code != http.StatusOK || !strings.Contains(w.Header().Get("Content-Security-Policy"), "script-src 'self'") ||
		!strings.Contains(page, "No notes yet.") || !strings.Contains(page, "Phone (no push registration)") ||
		!strings.Contains(page, "server operator can read them") {
		t.Fatalf("page = %d %s", w.Code, page)
	}
	key := between(page, `name="key" value="`, `"`)
	form := url.Values{"key": {key}, "title": {"Hi"}, "body": {"<b>bold</b>"}, "target": {phone.Device.ID}}
	if w := f.do("POST", "/inbox", form, alice); w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/inbox" {
		t.Fatalf("send = %d %s", w.Code, w.Body)
	}
	page = f.do("GET", "/inbox", nil, alice).Body.String()
	if !strings.Contains(page, "&lt;b&gt;bold&lt;/b&gt;") || !strings.Contains(page, "from the web") ||
		!strings.Contains(page, "Phone</span>: Device has no push registration") || !strings.Contains(page, `id="empty" hidden`) {
		t.Fatalf("list = %s", page)
	}
	if strings.Contains(page, key) {
		t.Fatal("the form must get a new key after sending")
	}
	if w := f.do("POST", "/inbox", form, alice); w.Code != http.StatusSeeOther || f.count("pushes") != 1 {
		t.Fatalf("resubmit = %d", w.Code)
	}
	form.Set("body", "edited")
	w = f.do("POST", "/inbox", form, alice)
	if w.Code != http.StatusConflict || !strings.Contains(w.Body.String(), "already sent") || f.count("pushes") != 1 {
		t.Fatalf("edited resubmit = %d", w.Code)
	}
	for name, tc := range map[string]struct {
		form url.Values
		code int
		text string
	}{
		"no key":     {url.Values{"body": {"x"}, "target": {"all"}}, http.StatusBadRequest, "The form expired"},
		"empty":      {url.Values{"key": {"k-empty"}, "body": {" "}, "target": {"all"}}, http.StatusUnprocessableEntity, "Write a note"},
		"bad device": {url.Values{"key": {"k-bad"}, "body": {"x"}, "target": {"missing"}}, http.StatusUnprocessableEntity, "no longer enrolled"},
		"too large":  {url.Values{"key": {"k-big"}, "body": {strings.Repeat("x", maxNoteRequestBytes)}, "target": {"all"}}, http.StatusRequestEntityTooLarge, "too long"},
	} {
		w := f.do("POST", "/inbox", tc.form, alice)
		if w.Code != tc.code || !strings.Contains(w.Body.String(), tc.text) {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	if w := f.do("POST", "/inbox", url.Values{"key": {"k5"}, "body": {"x"}, "target": {"all"}}, alice,
		"Origin", "https://evil.example", "Sec-Fetch-Site", "cross-site"); w.Code != http.StatusForbidden {
		t.Fatalf("cross-site send = %d", w.Code)
	}
	if w := f.do("GET", "/inbox.js", nil, ""); w.Code != http.StatusOK || !strings.HasPrefix(w.Header().Get("Content-Type"), "text/javascript") {
		t.Fatalf("script = %d %s", w.Code, w.Header().Get("Content-Type"))
	}
}

func between(s, start, end string) string {
	_, after, ok := strings.Cut(s, start)
	if !ok {
		return ""
	}
	v, _, _ := strings.Cut(after, end)
	return v
}

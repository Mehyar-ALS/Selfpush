package app

import (
	"context"
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"
)

// cryptoKeys returns a distinct pair of fake 32-byte public keys for seed.
func cryptoKeys(seed byte) cryptoKeyRequest {
	encryption := make([]byte, cryptoKeySize)
	signing := make([]byte, cryptoKeySize)
	encryption[0], signing[0] = seed, seed+1
	return cryptoKeyRequest{
		EncryptionPublicKey: base64.RawURLEncoding.EncodeToString(encryption),
		SigningPublicKey:    base64.RawURLEncoding.EncodeToString(signing),
	}
}

func (f *authFixture) registerKeys(t *testing.T, device exchangeResponse, seed byte) {
	t.Helper()
	path := "/api/v1/devices/" + device.Device.ID + "/crypto-keys"
	if w := f.api("PUT", path, cryptoKeys(seed), "", device.Token); w.Code != http.StatusNoContent {
		t.Fatalf("register keys = %d %s", w.Code, w.Body)
	}
}

type rosterJSON struct {
	ServerInstanceID string             `json:"server_instance_id"`
	Devices          []cryptoDeviceJSON `json:"devices"`
}

func (f *authFixture) roster(t *testing.T, token string) rosterJSON {
	t.Helper()
	w := f.api("GET", "/api/v1/crypto/roster", nil, "", token)
	if w.Code != http.StatusOK {
		t.Fatalf("roster = %d %s", w.Code, w.Body)
	}
	return decode[rosterJSON](t, w)
}

func signature(seed byte) string {
	return base64.RawURLEncoding.EncodeToString([]byte(strings.Repeat(string(rune(seed)), vouchSignatureSize)))
}

func TestCryptoWorksForEveryAccountSeparately(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.enroll(f.signIn("alice"), "Alice phone")
	bob := f.enroll(f.signIn("bob"), "Bob phone")
	f.registerKeys(t, alice, 1)
	f.registerKeys(t, bob, 3)

	aliceRoster, bobRoster := f.roster(t, alice.Token), f.roster(t, bob.Token)
	if len(aliceRoster.Devices) != 1 || aliceRoster.Devices[0].ID != alice.Device.ID {
		t.Fatalf("alice roster = %+v", aliceRoster.Devices)
	}
	if len(bobRoster.Devices) != 1 || bobRoster.Devices[0].ID != bob.Device.ID {
		t.Fatalf("bob roster = %+v", bobRoster.Devices)
	}
	if aliceRoster.ServerInstanceID == "" || aliceRoster.ServerInstanceID != bobRoster.ServerInstanceID {
		t.Fatal("accounts see different server instance IDs")
	}

	// No account reaches another's devices.
	if w := f.api("PUT", "/api/v1/crypto/vouches/"+bob.Device.ID, vouchRequest{Signature: signature(1)}, "", alice.Token); w.Code != http.StatusNotFound {
		t.Fatalf("vouch across accounts = %d %s", w.Code, w.Body)
	}
	message := pairingMessageRequest{To: bob.Device.ID, Body: "aGVsbG8"}
	if w := f.api("POST", "/api/v1/crypto/pairing-messages", message, "", alice.Token); w.Code != http.StatusNotFound {
		t.Fatalf("pairing message across accounts = %d %s", w.Code, w.Body)
	}
}

func TestVouchesAppearInTheRosterUntilRevoked(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	phone := f.enroll(session, "Phone")
	tablet := f.enroll(session, "Tablet")
	laptop := f.enroll(session, "Laptop")
	f.registerKeys(t, phone, 1)
	f.registerKeys(t, tablet, 3)

	vouch := func(voucher exchangeResponse, subject string, sig string) int {
		return f.api("PUT", "/api/v1/crypto/vouches/"+subject, vouchRequest{Signature: sig}, "", voucher.Token).Code
	}
	if code := vouch(phone, laptop.Device.ID, signature(1)); code != http.StatusConflict {
		t.Fatalf("vouch for a device without keys = %d", code)
	}
	if code := vouch(laptop, phone.Device.ID, signature(1)); code != http.StatusConflict {
		t.Fatalf("vouch by a device without keys = %d", code)
	}
	if code := vouch(phone, phone.Device.ID, signature(1)); code != http.StatusBadRequest {
		t.Fatalf("vouch for itself = %d", code)
	}
	if code := vouch(phone, tablet.Device.ID, signature(1)[:10]); code != http.StatusBadRequest {
		t.Fatalf("short signature = %d", code)
	}
	if code := vouch(phone, "dev_missing", signature(1)); code != http.StatusNotFound {
		t.Fatalf("vouch for unknown device = %d", code)
	}
	if w := f.api("PUT", "/api/v1/crypto/vouches/"+tablet.Device.ID, vouchRequest{Signature: signature(1)}, session, ""); w.Code != http.StatusForbidden {
		t.Fatalf("vouch from the website = %d", w.Code)
	}
	if code := vouch(phone, tablet.Device.ID, signature(1)); code != http.StatusNoContent {
		t.Fatalf("vouch = %d", code)
	}
	// Storing again replaces the signature.
	if code := vouch(phone, tablet.Device.ID, signature(2)); code != http.StatusNoContent {
		t.Fatalf("repeat vouch = %d", code)
	}
	if code := vouch(tablet, phone.Device.ID, signature(3)); code != http.StatusNoContent {
		t.Fatalf("reverse vouch = %d", code)
	}

	byID := func(r rosterJSON) map[string]cryptoDeviceJSON {
		out := map[string]cryptoDeviceJSON{}
		for _, d := range r.Devices {
			out[d.ID] = d
		}
		return out
	}
	devices := byID(f.roster(t, laptop.Token))
	if v := devices[tablet.Device.ID].Vouches; len(v) != 1 || v[0].By != phone.Device.ID || v[0].Signature != signature(2) {
		t.Fatalf("tablet vouches = %+v", v)
	}
	if v := devices[phone.Device.ID].Vouches; len(v) != 1 || v[0].By != tablet.Device.ID {
		t.Fatalf("phone vouches = %+v", v)
	}
	if v := devices[laptop.Device.ID].Vouches; v == nil || len(v) != 0 {
		t.Fatalf("laptop vouches = %#v", v)
	}

	if w := f.api("DELETE", "/api/v1/devices/"+phone.Device.ID, nil, "", phone.Token); w.Code != http.StatusNoContent {
		t.Fatalf("revoke = %d %s", w.Code, w.Body)
	}
	devices = byID(f.roster(t, tablet.Token))
	if v := devices[tablet.Device.ID].Vouches; len(v) != 0 {
		t.Fatalf("vouch by a revoked device kept: %+v", v)
	}
	var remaining int
	if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM device_vouches").Scan(&remaining); err != nil || remaining != 0 {
		t.Fatalf("vouches after revoke = %d, %v", remaining, err)
	}
}

func TestPairingMessagesAreDeliveredOnceAndExpire(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	phone := f.enroll(session, "Phone")
	tablet := f.enroll(session, "Tablet")

	send := func(from exchangeResponse, to, body string) *httptest.ResponseRecorder {
		return f.api("POST", "/api/v1/crypto/pairing-messages", pairingMessageRequest{To: to, Body: body}, "", from.Token)
	}
	take := func(device exchangeResponse) []pairingMessageJSON {
		t.Helper()
		w := f.api("GET", "/api/v1/crypto/pairing-messages", nil, "", device.Token)
		if w.Code != http.StatusOK {
			t.Fatalf("take = %d %s", w.Code, w.Body)
		}
		return decode[struct {
			Messages []pairingMessageJSON `json:"messages"`
		}](t, w).Messages
	}

	for name, body := range map[string]string{
		"empty":   "",
		"padded":  "aGVsbG8=",
		"invalid": "!!",
		"long":    base64.RawURLEncoding.EncodeToString(make([]byte, pairingMessageMaxBytes+1)),
	} {
		if w := send(phone, tablet.Device.ID, body); w.Code != http.StatusBadRequest {
			t.Fatalf("%s body = %d %s", name, w.Code, w.Body)
		}
	}
	if w := send(phone, phone.Device.ID, "aGVsbG8"); w.Code != http.StatusBadRequest {
		t.Fatalf("message to itself = %d", w.Code)
	}
	if w := send(phone, "dev_missing", "aGVsbG8"); w.Code != http.StatusNotFound {
		t.Fatalf("unknown recipient = %d", w.Code)
	}
	if w := f.api("POST", "/api/v1/crypto/pairing-messages", pairingMessageRequest{To: tablet.Device.ID, Body: "aGVsbG8"}, session, ""); w.Code != http.StatusForbidden {
		t.Fatalf("message from the website = %d", w.Code)
	}

	if w := send(phone, tablet.Device.ID, "Zmlyc3Q"); w.Code != http.StatusNoContent {
		t.Fatalf("send = %d %s", w.Code, w.Body)
	}
	if w := send(phone, tablet.Device.ID, "c2Vjb25k"); w.Code != http.StatusNoContent {
		t.Fatalf("send second = %d %s", w.Code, w.Body)
	}
	if got := take(phone); len(got) != 0 {
		t.Fatalf("sender received its own messages: %+v", got)
	}
	got := take(tablet)
	if len(got) != 2 || got[0].From != phone.Device.ID || got[0].Body != "Zmlyc3Q" || got[1].Body != "c2Vjb25k" {
		t.Fatalf("messages = %+v", got)
	}
	if again := take(tablet); len(again) != 0 {
		t.Fatalf("messages delivered twice: %+v", again)
	}

	for range pairingMessagesPerDevice {
		if w := send(phone, tablet.Device.ID, "aGVsbG8"); w.Code != http.StatusNoContent {
			t.Fatalf("fill mailbox = %d", w.Code)
		}
	}
	if w := send(phone, tablet.Device.ID, "aGVsbG8"); w.Code != http.StatusTooManyRequests {
		t.Fatalf("full mailbox = %d %s", w.Code, w.Body)
	}
	f.clock = f.clock.Add(pairingMessageLifetime)
	if got := take(tablet); len(got) != 0 {
		t.Fatalf("expired messages delivered: %d", len(got))
	}
	if w := send(phone, tablet.Device.ID, "aGVsbG8"); w.Code != http.StatusNoContent {
		t.Fatalf("send after expiry = %d", w.Code)
	}

	if w := f.api("DELETE", "/api/v1/devices/"+phone.Device.ID, nil, "", phone.Token); w.Code != http.StatusNoContent {
		t.Fatalf("revoke = %d", w.Code)
	}
	if got := take(tablet); len(got) != 0 {
		t.Fatalf("message from a revoked device delivered: %+v", got)
	}
}

type envelopeListJSON struct {
	Envelopes []envelopeJSON `json:"envelopes"`
}

func messageID(seed byte) string {
	id := make([]byte, envelopeMessageIDSize)
	id[0] = seed
	return base64.RawURLEncoding.EncodeToString(id)
}

func (f *authFixture) envelopes(t *testing.T, token string) []envelopeJSON {
	t.Helper()
	w := f.api("GET", "/api/v1/crypto/envelopes", nil, "", token)
	if w.Code != http.StatusOK {
		t.Fatalf("list envelopes = %d %s", w.Code, w.Body)
	}
	return decode[envelopeListJSON](t, w).Envelopes
}

func TestEnvelopesAreStoredForEveryRecipientOrNone(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	phone, tablet, laptop := f.enroll(session, "Phone"), f.enroll(session, "Tablet"), f.enroll(session, "Laptop")
	f.registerKeys(t, phone, 1)
	f.registerKeys(t, tablet, 3)
	expires := f.clock.Add(time.Hour).Unix()
	send := func(from exchangeResponse, req envelopeSendRequest) *httptest.ResponseRecorder {
		return f.api("POST", "/api/v1/crypto/envelopes", req, "", from.Token)
	}
	both := envelopeSendRequest{MessageID: messageID(1), ExpiresAt: expires, Envelopes: []envelopeSendItemJSON{
		{To: tablet.Device.ID, Body: "dG8tdGFibGV0"},
		{To: laptop.Device.ID, Body: "dG8tbGFwdG9w"},
	}}
	// The laptop has no keys, so nothing is stored for the tablet either.
	if w := send(phone, both); w.Code != http.StatusConflict || errorCode(t, w) != "RECIPIENT_UNAVAILABLE" ||
		!strings.Contains(w.Body.String(), laptop.Device.ID) {
		t.Fatalf("send with unready recipient = %d %s", w.Code, w.Body)
	}
	if got := f.envelopes(t, tablet.Token); len(got) != 0 {
		t.Fatalf("partial send stored: %+v", got)
	}
	f.registerKeys(t, laptop, 5)
	if w := send(phone, both); w.Code != http.StatusNoContent {
		t.Fatalf("send = %d %s", w.Code, w.Body)
	}
	// The same send again stores nothing new; the same ID with other bytes conflicts.
	if w := send(phone, both); w.Code != http.StatusNoContent {
		t.Fatalf("retry = %d %s", w.Code, w.Body)
	}
	changed := both
	changed.Envelopes = []envelopeSendItemJSON{{To: tablet.Device.ID, Body: "b3RoZXI"}}
	if w := send(phone, changed); w.Code != http.StatusConflict || errorCode(t, w) != "ENVELOPE_CONFLICT" {
		t.Fatalf("reused message ID = %d %s", w.Code, w.Body)
	}

	got := f.envelopes(t, tablet.Token)
	if len(got) != 1 || got[0].From != phone.Device.ID || got[0].Body != "dG8tdGFibGV0" ||
		got[0].MessageID != messageID(1) || got[0].ExpiresAt != expires {
		t.Fatalf("tablet envelopes = %+v", got)
	}
	if len(f.envelopes(t, phone.Token)) != 0 {
		t.Fatal("sender received its own envelopes")
	}
	// Only the recipient can acknowledge, and only once.
	path := "/api/v1/crypto/envelopes/" + strconv.FormatInt(got[0].ID, 10)
	if w := f.api("DELETE", path, nil, "", laptop.Token); w.Code != http.StatusNotFound {
		t.Fatalf("ack by another device = %d", w.Code)
	}
	if w := f.api("DELETE", path, nil, "", tablet.Token); w.Code != http.StatusNoContent {
		t.Fatalf("ack = %d %s", w.Code, w.Body)
	}
	if w := f.api("DELETE", path, nil, "", tablet.Token); w.Code != http.StatusNotFound {
		t.Fatalf("second ack = %d", w.Code)
	}
	if len(f.envelopes(t, tablet.Token)) != 0 || len(f.envelopes(t, laptop.Token)) != 1 {
		t.Fatal("acknowledging removed the wrong envelopes")
	}
	// A retry after delivery still isn't stored again.
	if w := send(phone, both); w.Code != http.StatusNoContent || len(f.envelopes(t, tablet.Token)) != 0 {
		t.Fatalf("retry after delivery = %d, stored again", w.Code)
	}
}

func TestEnvelopeSendsAreChecked(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	phone, tablet := f.enroll(session, "Phone"), f.enroll(session, "Tablet")
	bob := f.enroll(f.signIn("bob"), "Bob phone")
	f.registerKeys(t, phone, 1)
	f.registerKeys(t, tablet, 3)
	f.registerKeys(t, bob, 5)
	expires := f.clock.Add(time.Hour).Unix()
	to := func(id, body string) []envelopeSendItemJSON { return []envelopeSendItemJSON{{To: id, Body: body}} }
	tests := map[string]envelopeSendRequest{
		"short message ID": {MessageID: "AAAA", ExpiresAt: expires, Envelopes: to(tablet.Device.ID, "aGk")},
		"no envelopes":     {MessageID: messageID(1), ExpiresAt: expires},
		"to itself":        {MessageID: messageID(1), ExpiresAt: expires, Envelopes: to(phone.Device.ID, "aGk")},
		"empty body":       {MessageID: messageID(1), ExpiresAt: expires, Envelopes: to(tablet.Device.ID, "")},
		"padded body":      {MessageID: messageID(1), ExpiresAt: expires, Envelopes: to(tablet.Device.ID, "aGk=")},
		"too large": {MessageID: messageID(1), ExpiresAt: expires,
			Envelopes: to(tablet.Device.ID, base64.RawURLEncoding.EncodeToString(make([]byte, envelopeMaxBytes+1)))},
		"already expired": {MessageID: messageID(1), ExpiresAt: f.clock.Unix(), Envelopes: to(tablet.Device.ID, "aGk")},
		"beyond retention": {MessageID: messageID(1), ExpiresAt: f.clock.Add(defaultEnvelopeRetention + time.Second).Unix(),
			Envelopes: to(tablet.Device.ID, "aGk")},
		"twice to one device": {MessageID: messageID(1), ExpiresAt: expires,
			Envelopes: append(to(tablet.Device.ID, "aGk"), to(tablet.Device.ID, "aGk")...)},
	}
	for name, req := range tests {
		if w := f.api("POST", "/api/v1/crypto/envelopes", req, "", phone.Token); w.Code != http.StatusBadRequest {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	across := envelopeSendRequest{MessageID: messageID(1), ExpiresAt: expires, Envelopes: to(bob.Device.ID, "aGk")}
	if w := f.api("POST", "/api/v1/crypto/envelopes", across, "", phone.Token); w.Code != http.StatusConflict ||
		errorCode(t, w) != "RECIPIENT_UNAVAILABLE" {
		t.Fatalf("send to another account = %d %s", w.Code, w.Body)
	}
	if w := f.api("POST", "/api/v1/crypto/envelopes", across, session, ""); w.Code != http.StatusForbidden {
		t.Fatalf("send from the website = %d", w.Code)
	}
}

func TestEnvelopesEndWithRevocationExpiryAndDisable(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	admin := f.signIn("mehyar")
	session := f.member("alice")
	phone, tablet, laptop := f.enroll(session, "Phone"), f.enroll(session, "Tablet"), f.enroll(session, "Laptop")
	f.registerKeys(t, phone, 1)
	f.registerKeys(t, tablet, 3)
	f.registerKeys(t, laptop, 5)
	send := func(from exchangeResponse, seed byte, ttl time.Duration, recipients ...exchangeResponse) {
		t.Helper()
		req := envelopeSendRequest{MessageID: messageID(seed), ExpiresAt: f.clock.Add(ttl).Unix()}
		for _, r := range recipients {
			req.Envelopes = append(req.Envelopes, envelopeSendItemJSON{To: r.Device.ID, Body: "aGk"})
		}
		if w := f.api("POST", "/api/v1/crypto/envelopes", req, "", from.Token); w.Code != http.StatusNoContent {
			t.Fatalf("send = %d %s", w.Code, w.Body)
		}
	}
	count := func() (n int) {
		t.Helper()
		if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM envelopes").Scan(&n); err != nil {
			t.Fatal(err)
		}
		return n
	}

	send(phone, 1, time.Hour, tablet, laptop)
	send(tablet, 2, time.Hour, laptop)
	send(laptop, 3, time.Minute, tablet)
	// Revoking the phone cancels what it sent.
	if w := f.api("DELETE", "/api/v1/devices/"+phone.Device.ID, nil, "", phone.Token); w.Code != http.StatusNoContent {
		t.Fatalf("revoke = %d", w.Code)
	}
	if n := count(); n != 2 {
		t.Fatalf("envelopes after revoke = %d", n)
	}
	// Expired envelopes are hidden at once and deleted by the hourly prune.
	f.clock = f.clock.Add(time.Minute)
	if got := f.envelopes(t, tablet.Token); len(got) != 0 {
		t.Fatalf("expired envelope listed: %+v", got)
	}
	if err := f.auth.pruneEnvelopes(context.Background()); err != nil {
		t.Fatal(err)
	}
	if n := count(); n != 1 {
		t.Fatalf("envelopes after prune = %d", n)
	}
	// Disabling the account cancels the rest; re-enabling doesn't bring them back.
	aliceID := f.userID("alice")
	if w := f.post("/admin/accounts/"+aliceID+"/disable", admin, nil); w.Code != http.StatusSeeOther {
		t.Fatalf("disable = %d %s", w.Code, w.Body)
	}
	if n := count(); n != 0 {
		t.Fatalf("envelopes after disable = %d", n)
	}
}

func TestAVouchWakesTheOtherDevicesWithKeys(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	session := f.signIn("alice")
	phone, tablet := f.enroll(session, "Phone"), f.enroll(session, "Tablet")
	laptop, watch := f.enroll(session, "Laptop"), f.enroll(session, "Watch")
	f.registerKeys(t, phone, 1)
	f.registerKeys(t, tablet, 3)
	f.registerKeys(t, watch, 5)
	for _, d := range []exchangeResponse{phone, tablet, laptop} {
		f.registerPush(d.Token, d.Device.ID, "https://push.example.net/up/"+d.Device.Name)
	}
	bob := f.enroll(f.signIn("bob"), "Bob's phone")
	f.registerKeys(t, bob, 7)
	f.registerPush(bob.Token, bob.Device.ID, "https://push.example.net/up/bob")

	// Not the voucher, nor devices without keys or a push endpoint, nor another account's.
	endpoints, err := f.auth.cryptoWakeEndpoints(context.Background(), f.userID("alice"), phone.Device.ID)
	if err != nil || len(endpoints) != 1 || endpoints[0] != "https://push.example.net/up/Tablet" {
		t.Fatalf("endpoints = %v, %v", endpoints, err)
	}
	woken := make(chan string, 4)
	f.auth.pushClient = &http.Client{Transport: roundTripFunc(func(r *http.Request) (*http.Response, error) {
		woken <- r.URL.String()
		return &http.Response{StatusCode: http.StatusCreated, Body: http.NoBody, Request: r}, nil
	})}
	if w := f.api("PUT", "/api/v1/crypto/vouches/"+tablet.Device.ID, vouchRequest{Signature: signature(1)}, "", phone.Token); w.Code != http.StatusNoContent {
		t.Fatalf("vouch = %d %s", w.Code, w.Body)
	}
	select {
	case got := <-woken:
		if got != "https://push.example.net/up/Tablet" {
			t.Fatalf("woke %s", got)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the tablet was not woken")
	}
}

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

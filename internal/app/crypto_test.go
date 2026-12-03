package app

import (
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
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

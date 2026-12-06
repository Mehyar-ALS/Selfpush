package app

import (
	"net/http"
	"net/url"
	"os"
	"strconv"
	"testing"
	"time"
)

func TestDeletePush(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice, bob := f.signIn("alice"), f.signIn("bob")
	phone, tablet := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet")
	laptop := f.enroll(alice, "Laptop")
	start := decode[eventPage](t, f.events("", tablet.Token, 0)).Cursor
	kept := f.mustSend("", phone.Token, "k1", note("kept", tablet.Device.ID))
	id := f.upload(phone.Token, "report.pdf", []byte("pdf bytes"))
	gone := f.mustSend("", phone.Token, "k2", filePush(id, tablet.Device.ID))

	for name, tc := range map[string]struct {
		session, token string
		code           int
	}{
		"another account":           {bob, "", http.StatusNotFound},
		"a device it never reached": {"", laptop.Token, http.StatusNotFound},
		"anonymous":                 {"", "", http.StatusUnauthorized},
	} {
		if w := f.api("DELETE", "/api/v1/pushes/"+gone.ID, nil, tc.session, tc.token); w.Code != tc.code {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	if w := f.api("DELETE", "/api/v1/pushes/"+gone.ID, nil, "", tablet.Token); w.Code != http.StatusNoContent {
		t.Fatalf("delete = %d %s", w.Code, w.Body)
	}
	// Deleting it again is fine, so a retried request does no harm.
	if w := f.api("DELETE", "/api/v1/pushes/"+gone.ID, nil, alice, ""); w.Code != http.StatusNoContent {
		t.Fatalf("delete again = %d %s", w.Code, w.Body)
	}

	// The sender's list and lookups no longer have it, and its file is gone.
	if w := f.api("GET", "/api/v1/pushes/"+gone.ID, nil, "", phone.Token); w.Code != http.StatusNotFound {
		t.Fatalf("get deleted = %d %s", w.Code, w.Body)
	}
	list := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, alice, ""))
	if len(list.Pushes) != 1 || list.Pushes[0].ID != kept.ID {
		t.Fatalf("list after delete = %+v", list.Pushes)
	}
	if _, err := os.Stat(f.auth.attachmentPath(id)); !os.IsNotExist(err) {
		t.Fatalf("file still on disk: %v", err)
	}
	if w := f.download("", tablet.Token, id); w.Code != http.StatusNotFound {
		t.Fatalf("download deleted file = %d", w.Code)
	}

	// The feed tells the tablet, as an empty note older apps can still read.
	page := decode[eventPage](t, f.events("", tablet.Token, start))
	var deleted int
	for _, e := range page.Events {
		if e.Push.ID != gone.ID {
			continue
		}
		if e.Type != eventPushDeleted {
			t.Fatalf("event for the deleted push = %q", e.Type)
		}
		if e.Push.Title != "" || e.Push.Body != "" || e.Push.File != nil || e.Push.Recipients == nil || e.Push.Type != "note" {
			t.Fatalf("deleted push still carries content: %+v", e.Push)
		}
		deleted++
	}
	if deleted == 0 {
		t.Fatalf("no deletion in the feed: %+v", page.Events)
	}

	// Once its events are pruned, the empty row goes too.
	f.clock = f.clock.Add(eventRetention + time.Hour)
	if err := f.auth.pruneInbox(t.Context()); err != nil {
		t.Fatal(err)
	}
	var rows int
	if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM pushes WHERE id = ?", gone.ID).Scan(&rows); err != nil || rows != 0 {
		t.Fatalf("pruned rows = %d, %v", rows, err)
	}
}

func TestDeletePushCancelsDelivery(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone, tablet := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet")
	f.registerPush(tablet.Token, tablet.Device.ID, "https://push.example/tablet")
	p := f.mustSend("", phone.Token, "k1", note("late", tablet.Device.ID))
	if w := f.api("DELETE", "/api/v1/pushes/"+p.ID, nil, "", phone.Token); w.Code != http.StatusNoContent {
		t.Fatalf("delete = %d %s", w.Code, w.Body)
	}
	var pending int
	if err := f.auth.db.QueryRow("SELECT COUNT(*) FROM push_recipients WHERE state = 'pending'").Scan(&pending); err != nil || pending != 0 {
		t.Fatalf("pending hints = %d, %v", pending, err)
	}
	// The same send retried now makes a new push rather than answering with the deleted one.
	again := f.mustSend("", phone.Token, "k1", note("late", tablet.Device.ID))
	if again.ID == p.ID {
		t.Fatal("a retry answered with the deleted push")
	}
}

func TestClearPushes(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone, tablet := f.enroll(alice, "Phone"), f.enroll(alice, "Tablet")
	laptop := f.enroll(alice, "Laptop")
	f.mustSend("", phone.Token, "k1", note("one", tablet.Device.ID))
	other := f.mustSend("", laptop.Token, "k2", note("laptop to web only", phone.Device.ID))
	seen := f.mustSend("", tablet.Token, "k3", note("two", phone.Device.ID))
	f.clock = f.clock.Add(time.Minute)
	later := f.mustSend(alice, "", "k4", note("after the phone looked", tablet.Device.ID))

	if w := f.api("DELETE", "/api/v1/pushes?until=yesterday", nil, "", tablet.Token); w.Code != http.StatusBadRequest {
		t.Fatalf("bad until = %d", w.Code)
	}
	// The tablet clears what it showed; a push to the phone alone is not its to clear.
	w := f.api("DELETE", "/api/v1/pushes?until="+url.QueryEscape(seen.CreatedAt.Format(time.RFC3339)), nil, "", tablet.Token)
	if w.Code != http.StatusOK || decode[map[string]int](t, w)["deleted"] != 2 {
		t.Fatalf("clear = %d %s", w.Code, w.Body)
	}
	list := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, alice, ""))
	if len(list.Pushes) != 2 || list.Pushes[0].ID != later.ID || list.Pushes[1].ID != other.ID {
		t.Fatalf("left after clear = %+v", list.Pushes)
	}

	// The website clears everything the page showed.
	until := strconv.FormatInt(f.clock.Unix(), 10)
	if w := f.post("/inbox/clear", alice, url.Values{"until": {until}}); w.Code != http.StatusSeeOther {
		t.Fatalf("clear page = %d %s", w.Code, w.Body)
	}
	if n := len(decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, alice, "")).Pushes); n != 0 {
		t.Fatalf("%d pushes left after clearing on the website", n)
	}
}

func TestDeletePushPage(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	tablet := f.enroll(alice, "Tablet")
	p := f.mustSend(alice, "", "k1", note("from the web", tablet.Device.ID))
	w := f.post("/inbox/"+p.ID+"/delete", alice, url.Values{"show": {"web"}, "q": {"from"}})
	if w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/inbox?q=from&show=web" {
		t.Fatalf("delete page = %d %q", w.Code, w.Header().Get("Location"))
	}
	if w := f.api("GET", "/api/v1/pushes/"+p.ID, nil, alice, ""); w.Code != http.StatusNotFound {
		t.Fatalf("get after delete = %d", w.Code)
	}
	// Signed out, nothing is deleted.
	p2 := f.mustSend(alice, "", "k2", note("stays", tablet.Device.ID))
	if w := f.post("/inbox/"+p2.ID+"/delete", "", nil); w.Code == http.StatusSeeOther && w.Header().Get("Location") == "/inbox" {
		t.Fatal("deleted without a session")
	}
	if w := f.api("GET", "/api/v1/pushes/"+p2.ID, nil, alice, ""); w.Code != http.StatusOK {
		t.Fatalf("get kept = %d", w.Code)
	}
}

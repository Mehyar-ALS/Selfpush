package app

import (
	"bytes"
	"image"
	"image/png"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/textproto"
	"net/url"
	"strings"
	"testing"
	"time"
)

func TestTabsAndTheme(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	f.auth.version = "1.2.3"
	alice := f.signIn("alice")
	page := f.do("GET", "/devices", nil, alice).Body.String()
	if !strings.Contains(page, `href="/devices" aria-current="page"`) || !strings.Contains(page, ">v1.2.3<") ||
		!strings.Contains(page, `<meta name="color-scheme" content="light dark">`) {
		t.Fatalf("devices page = %s", page)
	}

	w := f.do("POST", "/theme", url.Values{"theme": {"dark"}, "back": {"/devices"}}, alice)
	c := f.cookie(w, themeCookie)
	if w.Code != http.StatusSeeOther || w.Header().Get("Location") != "/devices" || c == nil || c.Value != "dark" {
		t.Fatalf("choose dark = %d %q %+v", w.Code, w.Header().Get("Location"), c)
	}
	page = f.do("GET", "/devices", nil, alice, "Cookie", "theme=dark").Body.String()
	if !strings.Contains(page, `<meta name="color-scheme" content="dark">`) ||
		!strings.Contains(page, `value="dark" aria-pressed="true"`) {
		t.Fatalf("the chosen theme must apply and show as chosen: %s", page)
	}
	w = f.do("POST", "/theme", url.Values{"theme": {"auto"}, "back": {"//evil.example/"}}, alice)
	if c := f.cookie(w, themeCookie); w.Header().Get("Location") != "/" || c == nil || c.MaxAge >= 0 {
		t.Fatalf("auto = %q %+v; it must forget the choice and stay on this site", w.Header().Get("Location"), c)
	}
	for path, want := range map[string]string{"/inbox?show=x": "/inbox?show=x", "https://x": "/", `/\x`: "/", "": "/"} {
		if got := localPath(path); got != want {
			t.Errorf("localPath(%q) = %q, want %q", path, got, want)
		}
	}
}

func (f *authFixture) cookie(w *httptest.ResponseRecorder, name string) *http.Cookie {
	for _, c := range w.Result().Cookies() {
		if c.Name == name {
			return c
		}
	}
	return nil
}

func TestPushesFilterAndLinks(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone")
	laptop := f.enroll(alice, "Laptop")
	send := func(body, target string, show ...string) *httptest.ResponseRecorder {
		key := between(f.do("GET", "/inbox", nil, alice).Body.String(), `name="key" value="`, `"`)
		form := url.Values{"key": {key}, "body": {body}, "target": {target}}
		if len(show) > 0 {
			form.Set("show", show[0])
		}
		return f.do("POST", "/inbox", form, alice)
	}
	send("for the phone", phone.Device.ID)
	if w := send("  https://example.com/page  ", laptop.Device.ID, laptop.Device.ID); w.Code != http.StatusSeeOther ||
		w.Header().Get("Location") != "/inbox?show="+laptop.Device.ID {
		t.Fatalf("send link = %d %q; it must return to the chosen filter", w.Code, w.Header().Get("Location"))
	}
	list := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, alice, ""))
	if len(list.Pushes) != 2 || list.Pushes[0].Type != "link" || list.Pushes[0].URL != "https://example.com/page" ||
		list.Pushes[0].Body != "" || list.Pushes[1].Type != "note" {
		t.Fatalf("a pasted link must be sent as a link: %+v", list.Pushes)
	}

	page := f.do("GET", "/inbox?show="+laptop.Device.ID, nil, alice).Body.String()
	if !strings.Contains(page, "example.com") || strings.Contains(page, "for the phone") ||
		!strings.Contains(page, `<option value="`+laptop.Device.ID+`" selected>Laptop</option>`) {
		t.Fatalf("laptop filter = %s", page)
	}
	if page := f.do("GET", "/inbox?show=web", nil, alice).Body.String(); !strings.Contains(page, "for the phone") {
		t.Fatal("pushes sent from the website must match the website filter")
	}
	if page := f.do("GET", "/inbox?show=automation", nil, alice).Body.String(); !strings.Contains(page, "Nothing here for this filter.") {
		t.Fatal("no automation pushes were sent")
	}
	if page := f.do("GET", "/inbox?show=unknown", nil, alice).Body.String(); !strings.Contains(page, "for the phone") ||
		!strings.Contains(page, `<option value="" selected>All pushes</option>`) {
		t.Fatal("an unknown filter must show everything")
	}
	if page := f.do("GET", "/inbox", nil, alice, "Cookie", "tz=Europe/Berlin").Body.String(); !strings.Contains(page, ">Today</h2>") ||
		strings.Contains(page, " UTC</time>") {
		t.Fatal("with a time zone, times must be local and grouped by day")
	}

	for in, want := range map[string]bool{"https://a.example/x": true, "http://a.example": true, "a.example": false,
		"https://a.example/x and more": false, "javascript:alert(1)": false, "": false} {
		if _, ok := bareLink(in); ok != want {
			t.Errorf("bareLink(%q) = %v, want %v", in, ok, want)
		}
	}
}

func TestImagePreview(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone")
	var img bytes.Buffer
	if err := png.Encode(&img, image.NewGray(image.Rect(0, 0, 2, 2))); err != nil {
		t.Fatal(err)
	}
	sendAs := func(name, mediaType string, content []byte) {
		key := between(f.do("GET", "/inbox", nil, alice).Body.String(), `name="key" value="`, `"`)
		var buf bytes.Buffer
		mw := multipart.NewWriter(&buf)
		mw.WriteField("key", key)
		mw.WriteField("target", phone.Device.ID)
		h := textproto.MIMEHeader{}
		h.Set("Content-Disposition", `form-data; name="file"; filename="`+name+`"`)
		h.Set("Content-Type", mediaType)
		part, _ := mw.CreatePart(h)
		part.Write(content)
		mw.Close()
		req := httptest.NewRequest("POST", "/inbox", &buf)
		req.Header.Set("Content-Type", mw.FormDataContentType())
		req.AddCookie(&http.Cookie{Name: f.auth.cookieName, Value: alice})
		w := httptest.NewRecorder()
		f.handler.ServeHTTP(w, req)
		if w.Code != http.StatusSeeOther {
			t.Fatalf("send %s = %d %s", name, w.Code, w.Body)
		}
	}
	sendAs("dot.png", "image/png", img.Bytes())
	// Declared as an image, but it is a page: it must never be served inline.
	sendAs("trick.png", "image/png", []byte("<html><script>alert(1)</script></html>"))
	list := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, alice, ""))
	trick, dot := list.Pushes[0].File, list.Pushes[1].File

	page := f.do("GET", "/inbox", nil, alice).Body.String()
	if !strings.Contains(page, `<img src="`+previewURL(dot.ID)+`"`) {
		t.Fatalf("image push must show a preview: %s", page)
	}
	w := f.api("GET", previewURL(dot.ID), nil, alice, "")
	if w.Code != http.StatusOK || w.Header().Get("Content-Type") != "image/png" || !bytes.Equal(w.Body.Bytes(), img.Bytes()) ||
		w.Header().Get("Content-Security-Policy") != downloadCSP || !strings.HasPrefix(w.Header().Get("Content-Disposition"), "inline") {
		t.Fatalf("preview = %d %v", w.Code, w.Header())
	}
	if w := f.api("GET", previewURL(trick.ID), nil, alice, ""); w.Code != http.StatusUnsupportedMediaType {
		t.Fatalf("disguised page preview = %d %s", w.Code, w.Body)
	}
	bob := f.signIn("bob")
	if w := f.api("GET", previewURL(dot.ID), nil, bob, ""); w.Code != http.StatusNotFound {
		t.Fatalf("another account's preview = %d", w.Code)
	}
}

func TestDevicesShowDeliveryAndPresence(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone")
	page := f.do("GET", "/devices", nil, alice).Body.String()
	if !strings.Contains(page, `data-label="Delivery">Selfpush connection`) || !strings.Contains(page, "Last online") ||
		strings.Contains(page, "Online now") {
		t.Fatalf("devices page = %s", page)
	}
	sub := f.auth.live.subscribe(f.userID("alice"), phone.Device.ID, "")
	defer f.auth.live.unsubscribe(sub)
	if page := f.do("GET", "/devices", nil, alice).Body.String(); !strings.Contains(page, "Online now") {
		t.Fatal("a device holding the live connection must show as online")
	}

	now := time.Date(2026, 12, 6, 12, 0, 0, 0, time.UTC)
	for d, want := range map[time.Duration]string{30 * time.Second: "just now", 5 * time.Minute: "5 min ago",
		90 * time.Minute: "1 hour ago", 5 * time.Hour: "5 hours ago", 30 * time.Hour: "yesterday", 72 * time.Hour: "3 days ago",
		10 * 24 * time.Hour: "on 26 Nov 2026"} {
		if got := ago(now.Add(-d), now, time.UTC); got != want {
			t.Errorf("ago(%v) = %q, want %q", d, got, want)
		}
	}
}

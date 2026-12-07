package app

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func sum256(b []byte) string {
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

func (f *authFixture) reserve(session, bearer, name string, size int64) *httptest.ResponseRecorder {
	f.t.Helper()
	return f.api("POST", "/api/v1/uploads", map[string]any{"file_name": name, "media_type": "text/plain", "size": size},
		session, bearer)
}

func (f *authFixture) mustReserve(bearer, name string, size int64) uploadJSON {
	f.t.Helper()
	w := f.reserve("", bearer, name, size)
	if w.Code != http.StatusCreated {
		f.t.Fatalf("reserve = %d %s", w.Code, w.Body)
	}
	return decode[uploadJSON](f.t, w)
}

// putContent sends body as upload content. A negative length sends it
// chunked, without a Content-Length.
func (f *authFixture) putContent(bearer, id string, body []byte, length int64) *httptest.ResponseRecorder {
	f.t.Helper()
	req := httptest.NewRequest("PUT", "/api/v1/uploads/"+id+"/content", bytes.NewReader(body))
	req.ContentLength = length
	req.Header.Set("Content-Type", "application/octet-stream")
	req.Header.Set("Authorization", "Bearer "+bearer)
	w := httptest.NewRecorder()
	f.handler.ServeHTTP(w, req)
	return w
}

func (f *authFixture) completeUpload(bearer, id, sum string) *httptest.ResponseRecorder {
	f.t.Helper()
	return f.api("POST", "/api/v1/uploads/"+id+"/completion", map[string]string{"sha256": sum}, "", bearer)
}

// upload transfers content as a complete upload of the device.
func (f *authFixture) upload(bearer, name string, content []byte) string {
	f.t.Helper()
	u := f.mustReserve(bearer, name, int64(len(content)))
	if w := f.putContent(bearer, u.ID, content, int64(len(content))); w.Code != http.StatusOK {
		f.t.Fatalf("put = %d %s", w.Code, w.Body)
	}
	if w := f.completeUpload(bearer, u.ID, sum256(content)); w.Code != http.StatusOK {
		f.t.Fatalf("complete = %d %s", w.Code, w.Body)
	}
	return u.ID
}

func filePush(uploadID string, devices ...string) map[string]any {
	if len(devices) == 0 {
		return map[string]any{"type": "file", "upload_id": uploadID, "all_devices": true}
	}
	return map[string]any{"type": "file", "upload_id": uploadID, "device_ids": devices}
}

func (f *authFixture) download(session, bearer, id string, headers ...string) *httptest.ResponseRecorder {
	f.t.Helper()
	return f.api("GET", attachmentURL(id), nil, session, bearer, headers...)
}

func TestUploadTransfer(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	f.auth.uploadMaxBytes = 64
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone").Token
	laptop := f.enroll(alice, "Laptop").Token

	if w := f.reserve("", phone, "big.bin", 65); w.Code != http.StatusRequestEntityTooLarge || errorCode(t, w) != "FILE_TOO_LARGE" {
		t.Fatalf("over the limit = %d %s", w.Code, w.Body)
	}
	for name, body := range map[string]any{
		"negative size": map[string]any{"file_name": "a", "size": -1},
		"no size":       map[string]any{"file_name": "a"},
		"bad name":      map[string]any{"file_name": strings.Repeat("n", 256), "size": 1},
	} {
		if w := f.api("POST", "/api/v1/uploads", body, "", phone); w.Code != http.StatusBadRequest {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	if w := f.reserve("", "", "a", 1); w.Code != http.StatusUnauthorized {
		t.Fatalf("anonymous = %d", w.Code)
	}
	f.mustReserve(phone, "exact.bin", 64)

	content := []byte("hello, file\n")
	w := f.api("POST", "/api/v1/uploads", map[string]any{"file_name": "../dir\\note\u202e.txt",
		"media_type": "text/html; charset=utf-8", "size": len(content)}, "", phone)
	if w.Code != http.StatusCreated {
		t.Fatalf("reserve = %d %s", w.Code, w.Body)
	}
	u := decode[uploadJSON](t, w)
	if u.FileName != "note.txt" || u.MediaType != "text/html" || u.State != "reserved" || u.Size != int64(len(content)) ||
		w.Header().Get("Location") != "/api/v1/uploads/"+u.ID || !u.ExpiresAt.Equal(f.clock.Add(uploadReservationTTL)) {
		t.Fatalf("upload = %+v %s", u, w.Header().Get("Location"))
	}
	bob := f.signIn("bob")
	for name, w := range map[string]*httptest.ResponseRecorder{
		"other device":  f.api("GET", "/api/v1/uploads/"+u.ID, nil, "", laptop),
		"web session":   f.api("GET", "/api/v1/uploads/"+u.ID, nil, alice, ""),
		"other account": f.api("GET", "/api/v1/uploads/"+u.ID, nil, bob, ""),
		"other put":     f.putContent(laptop, u.ID, content, int64(len(content))),
	} {
		if w.Code != http.StatusNotFound {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}

	for name, tc := range map[string]struct {
		body   []byte
		length int64
		code   string
	}{
		"declared short":  {content[:5], 5, "SIZE_MISMATCH"},
		"chunked short":   {content[:5], -1, "UPLOAD_INCOMPLETE"},
		"chunked too big": {append(append([]byte{}, content...), 'x'), -1, "SIZE_MISMATCH"},
	} {
		if w := f.putContent(phone, u.ID, tc.body, tc.length); w.Code != http.StatusBadRequest || errorCode(t, w) != tc.code {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	if w := f.send("", phone, "k-early", filePush(u.ID)); w.Code != http.StatusConflict || errorCode(t, w) != "UPLOAD_NOT_READY" {
		t.Fatalf("send before upload = %d %s", w.Code, w.Body)
	}
	if w := f.putContent(phone, u.ID, content, -1); w.Code != http.StatusOK || decode[uploadJSON](t, w).SHA256 != sum256(content) {
		t.Fatalf("put = %d %s", w.Code, w.Body)
	}
	if w := f.send("", phone, "k-early", filePush(u.ID)); w.Code != http.StatusConflict {
		t.Fatalf("send before completion = %d %s", w.Code, w.Body)
	}
	// A wrong checksum discards the content, and the client sends it again.
	if w := f.completeUpload(phone, u.ID, sum256([]byte("other"))); w.Code != http.StatusUnprocessableEntity ||
		errorCode(t, w) != "CHECKSUM_MISMATCH" {
		t.Fatalf("wrong checksum = %d %s", w.Code, w.Body)
	}
	if _, err := os.Stat(f.auth.attachmentPath(u.ID)); !os.IsNotExist(err) {
		t.Fatalf("content after mismatch: %v", err)
	}
	if got := decode[uploadJSON](t, f.api("GET", "/api/v1/uploads/"+u.ID, nil, "", phone)); got.State != "reserved" || got.SHA256 != "" {
		t.Fatalf("after mismatch = %+v", got)
	}
	if w := f.completeUpload(phone, u.ID, "xyz"); w.Code != http.StatusBadRequest {
		t.Fatalf("malformed checksum = %d", w.Code)
	}
	if w := f.completeUpload(phone, u.ID, sum256(content)); w.Code != http.StatusConflict || errorCode(t, w) != "UPLOAD_STATE" {
		t.Fatalf("complete without content = %d %s", w.Code, w.Body)
	}
	f.putContent(phone, u.ID, content, int64(len(content)))
	for range 2 {
		if w := f.completeUpload(phone, u.ID, strings.ToUpper(sum256(content))); w.Code != http.StatusOK ||
			decode[uploadJSON](t, w).State != "complete" {
			t.Fatalf("complete = %d %s", w.Code, w.Body)
		}
	}
	if w := f.putContent(phone, u.ID, content, int64(len(content))); w.Code != http.StatusConflict || errorCode(t, w) != "UPLOAD_STATE" {
		t.Fatalf("put after completion = %d %s", w.Code, w.Body)
	}
	// Another device of the account cannot send the upload.
	if w := f.send("", laptop, "k-steal", filePush(u.ID)); w.Code != http.StatusConflict {
		t.Fatalf("send by another device = %d %s", w.Code, w.Body)
	}
}

func TestFilePushDownload(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone")
	laptop := f.enroll(alice, "Laptop")
	tablet := f.enroll(alice, "Tablet")
	bob := f.signIn("bob")

	content := bytes.Repeat([]byte("0123456789"), 1000)
	id := f.upload(phone.Token, `report "final".pdf`, content)
	push := f.mustSend("", phone.Token, "k-file", filePush(id, laptop.Device.ID))
	if push.Type != "file" || push.File == nil || push.File.ID != id || push.File.Name != `report "final".pdf` ||
		push.File.Size != int64(len(content)) || push.File.SHA256 != sum256(content) || push.File.Expired ||
		push.File.ContentURL != attachmentURL(id) || !push.File.ExpiresAt.Equal(f.clock.Add(defaultUploadRetention)) {
		t.Fatalf("push = %+v file = %+v", push, push.File)
	}
	if w := f.send("", phone.Token, "k-file", filePush(id, laptop.Device.ID)); w.Code != http.StatusOK ||
		w.Header().Get("Idempotent-Replayed") != "true" {
		t.Fatalf("replay = %d %s", w.Code, w.Body)
	}
	if w := f.send("", phone.Token, "k-again", filePush(id, laptop.Device.ID)); w.Code != http.StatusConflict {
		t.Fatalf("second push of one upload = %d %s", w.Code, w.Body)
	}
	if w := f.send("", phone.Token, "k-mixed", map[string]any{"type": "note", "body": "x", "upload_id": id,
		"all_devices": true}); w.Code != http.StatusBadRequest {
		t.Fatalf("note with upload = %d %s", w.Code, w.Body)
	}

	for name, w := range map[string]*httptest.ResponseRecorder{
		"recipient": f.download("", laptop.Token, id),
		"sender":    f.download("", phone.Token, id),
		"web":       f.download(alice, "", id),
	} {
		h := w.Header()
		if w.Code != http.StatusOK || !bytes.Equal(w.Body.Bytes(), content) ||
			h.Get("Content-Type") != "application/octet-stream" || h.Get("X-Content-Type-Options") != "nosniff" ||
			h.Get("Content-Disposition") != `attachment; filename="report \"final\".pdf"` ||
			h.Get("Content-Security-Policy") != downloadCSP || h.Get("ETag") != `"`+sum256(content)+`"` {
			t.Fatalf("%s download = %d %v", name, w.Code, h)
		}
	}
	w := f.download("", laptop.Token, id, "Range", "bytes=10-19")
	if w.Code != http.StatusPartialContent || w.Body.String() != "0123456789" {
		t.Fatalf("range = %d %q", w.Code, w.Body)
	}
	for name, w := range map[string]*httptest.ResponseRecorder{
		"not a recipient": f.download("", tablet.Token, id),
		"other account":   f.download(bob, "", id),
		"unknown":         f.download(alice, "", newPushID()),
	} {
		if w.Code != http.StatusNotFound {
			t.Fatalf("%s = %d", name, w.Code)
		}
	}

	// At the end of retention the content is deleted and clients learn the
	// file expired.
	cursor := decode[eventPage](t, f.events("", laptop.Token, 0)).Cursor
	f.clock = f.clock.Add(defaultUploadRetention)
	if w := f.download("", laptop.Token, id); w.Code != http.StatusGone || errorCode(t, w) != "ATTACHMENT_EXPIRED" {
		t.Fatalf("expired download = %d %s", w.Code, w.Body)
	}
	if err := f.auth.pruneUploads(t.Context()); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(f.auth.attachmentPath(id)); !os.IsNotExist(err) {
		t.Fatalf("expired content kept: %v", err)
	}
	events := decode[eventPage](t, f.events("", laptop.Token, cursor)).Events
	if len(events) != 1 || events[0].Type != "push.updated" || events[0].Push.File == nil || !events[0].Push.File.Expired {
		t.Fatalf("events = %+v", events)
	}
	if w := f.download("", laptop.Token, id); w.Code != http.StatusGone {
		t.Fatalf("download after prune = %d", w.Code)
	}
	_, alice = f.login("alice", goodPassword, "")
	if !strings.Contains(f.do("GET", "/inbox", nil, alice).Body.String(), "expired and deleted") {
		t.Fatal("the inbox page must show the file expired")
	}
}

func TestUploadReservations(t *testing.T) {
	f := mustFixture(t, t.TempDir(), "")
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone").Token
	var first uploadJSON
	for i := range maxPendingUploads {
		u := f.mustReserve(phone, "f", 3)
		if i == 0 {
			first = u
			f.putContent(phone, u.ID, []byte("abc"), 3)
		}
	}
	if w := f.reserve("", phone, "f", 1); w.Code != http.StatusTooManyRequests || errorCode(t, w) != "TOO_MANY_UPLOADS" {
		t.Fatalf("too many = %d %s", w.Code, w.Body)
	}
	f.clock = f.clock.Add(uploadReservationTTL)
	if w := f.api("GET", "/api/v1/uploads/"+first.ID, nil, "", phone); w.Code != http.StatusGone || errorCode(t, w) != "UPLOAD_EXPIRED" {
		t.Fatalf("expired upload = %d %s", w.Code, w.Body)
	}
	if w := f.putContent(phone, first.ID, []byte("abc"), 3); w.Code != http.StatusGone {
		t.Fatalf("put to expired = %d", w.Code)
	}
	f.mustReserve(phone, "f", 1)
	if err := f.auth.pruneUploads(t.Context()); err != nil {
		t.Fatal(err)
	}
	if n := f.count("uploads"); n != 1 {
		t.Fatalf("uploads after prune = %d", n)
	}
	if _, err := os.Stat(f.auth.attachmentPath(first.ID)); !os.IsNotExist(err) {
		t.Fatalf("abandoned content kept: %v", err)
	}
}

// TestPruneUploadFiles removes only files that no live upload owns.
func TestPruneUploadFiles(t *testing.T) {
	dir := t.TempDir()
	f := mustFixture(t, dir, "")
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone")
	laptop := f.enroll(alice, "Laptop")
	kept := f.upload(phone.Token, "kept.txt", []byte("kept"))
	f.mustSend("", phone.Token, "k1", filePush(kept, laptop.Device.ID))
	pending := f.upload(phone.Token, "pending.txt", []byte("pending"))

	attach := filepath.Join(dir, "attachments")
	write := func(name string, age time.Duration) string {
		path := filepath.Join(attach, name)
		if err := os.WriteFile(path, []byte("x"), 0600); err != nil {
			t.Fatal(err)
		}
		if err := os.Chtimes(path, f.clock.Add(-age), f.clock.Add(-age)); err != nil {
			t.Fatal(err)
		}
		return path
	}
	stray := write(newPushID(), 0)
	oldTemp := write(uploadTempPrefix+"old", 2*uploadTempMaxAge)
	newTemp := write(uploadTempPrefix+"new", 0)
	other := write("fixture.txt", 0)
	if err := f.auth.pruneUploads(t.Context()); err != nil {
		t.Fatal(err)
	}
	for path, want := range map[string]bool{stray: false, oldTemp: false, newTemp: true, other: true,
		f.auth.attachmentPath(kept): true, f.auth.attachmentPath(pending): true} {
		if _, err := os.Stat(path); (err == nil) != want {
			t.Fatalf("%s exists = %v, want %v", filepath.Base(path), err == nil, want)
		}
	}

	// Deleting an account deletes its pushes and uploads; the sweep then
	// removes the content.
	if _, err := f.auth.db.Exec("DELETE FROM users WHERE id = 'alice-id'"); err != nil {
		t.Fatal(err)
	}
	if n := f.count("uploads"); n != 0 {
		t.Fatalf("uploads after account deletion = %d", n)
	}
	if err := f.auth.pruneUploads(t.Context()); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(f.auth.attachmentPath(kept)); !os.IsNotExist(err) {
		t.Fatalf("content of a deleted account kept: %v", err)
	}
}

// sendFileForm posts the inbox form as multipart/form-data.
func (f *authFixture) sendFileForm(session string, fields map[string]string, fileName string, content []byte) *httptest.ResponseRecorder {
	f.t.Helper()
	var buf bytes.Buffer
	mw := multipart.NewWriter(&buf)
	for k, v := range fields {
		mw.WriteField(k, v)
	}
	fw, err := mw.CreateFormFile("file", fileName)
	if err != nil {
		f.t.Fatal(err)
	}
	fw.Write(content)
	mw.Close()
	req := httptest.NewRequest("POST", "/inbox", &buf)
	req.Header.Set("Content-Type", mw.FormDataContentType())
	req.AddCookie(&http.Cookie{Name: f.auth.cookieName, Value: session})
	w := httptest.NewRecorder()
	f.handler.ServeHTTP(w, req)
	return w
}

func TestInboxPageFiles(t *testing.T) {
	dir := t.TempDir()
	f := mustFixture(t, dir, "")
	f.auth.uploadMaxBytes = 1 << 10
	alice := f.signIn("alice")
	phone := f.enroll(alice, "Phone")
	page := f.do("GET", "/inbox", nil, alice).Body.String()
	if !strings.Contains(page, `enctype="multipart/form-data"`) || !strings.Contains(page, "1.0 KiB") {
		t.Fatalf("form = %s", page)
	}
	key := between(page, `name="key" value="`, `"`)
	fields := map[string]string{"key": key, "title": "", "body": "", "url": "", "target": phone.Device.ID}
	content := []byte("from the browser")
	if w := f.sendFileForm(alice, fields, `C:\Users\me\photo<1>.jpg`, content); w.Code != http.StatusSeeOther {
		t.Fatalf("send file = %d %s", w.Code, w.Body)
	}
	// A resubmitted form sends nothing new.
	if w := f.sendFileForm(alice, fields, "photo.jpg", content); w.Code != http.StatusSeeOther || f.count("uploads") != 1 {
		t.Fatalf("resubmit = %d, uploads %d", w.Code, f.count("uploads"))
	}
	list := decode[pushList](t, f.api("GET", "/api/v1/pushes", nil, "", phone.Token))
	if len(list.Pushes) != 1 || list.Pushes[0].File == nil || list.Pushes[0].File.Name != "photo<1>.jpg" ||
		list.Pushes[0].Title != "" || list.Pushes[0].File.SHA256 != sum256(content) {
		t.Fatalf("pushes = %+v", list.Pushes)
	}
	file := list.Pushes[0].File
	if w := f.download("", phone.Token, file.ID); !bytes.Equal(w.Body.Bytes(), content) {
		t.Fatalf("download = %d %q", w.Code, w.Body)
	}
	page = f.do("GET", "/inbox", nil, alice).Body.String()
	if !strings.Contains(page, "photo&lt;1&gt;.jpg") || !strings.Contains(page, `href="`+attachmentURL(file.ID)+`"`) ||
		!strings.Contains(page, "16 bytes") {
		t.Fatalf("list = %s", page)
	}

	key = between(page, `name="key" value="`, `"`)
	for name, tc := range map[string]struct {
		fields  map[string]string
		content []byte
		code    int
		text    string
	}{
		"too large": {map[string]string{"key": key, "target": "all"}, make([]byte, 1<<10+1), http.StatusRequestEntityTooLarge, "at most 1.0 KiB"},
		"with link": {map[string]string{"key": key, "url": "https://example.com/", "target": "all"}, content,
			http.StatusUnprocessableEntity, "not both"},
		"bad device": {map[string]string{"key": key, "target": "missing"}, content, http.StatusUnprocessableEntity,
			"Choose the file again"},
		"no key": {map[string]string{"target": "all"}, content, http.StatusBadRequest, "form expired"},
	} {
		w := f.sendFileForm(alice, tc.fields, "a.txt", tc.content)
		if w.Code != tc.code || !strings.Contains(w.Body.String(), tc.text) {
			t.Fatalf("%s = %d %s", name, w.Code, w.Body)
		}
	}
	if n := f.count("uploads"); n != 1 {
		t.Fatalf("rejected forms left uploads: %d", n)
	}
	entries, err := os.ReadDir(filepath.Join(dir, "attachments"))
	if err != nil {
		t.Fatal(err)
	}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), uploadTempPrefix) {
			t.Fatalf("temporary file left: %s", e.Name())
		}
	}
}

func TestSizeText(t *testing.T) {
	for n, want := range map[int64]string{0: "0 bytes", 1023: "1023 bytes", 1024: "1.0 KiB", 100 << 20: "100.0 MiB",
		3 << 30: "3.0 GiB", 5 << 40: "5120.0 GiB"} {
		if got := sizeText(n); got != want {
			t.Fatalf("sizeText(%d) = %q, want %q", n, got, want)
		}
	}
}

// deadlineRecorder is a ResponseWriter that records the deadlines an
// http.ResponseController sets on it.
type deadlineRecorder struct {
	*httptest.ResponseRecorder
	read, write time.Time
}

func (d *deadlineRecorder) SetReadDeadline(t time.Time) error  { d.read = t; return nil }
func (d *deadlineRecorder) SetWriteDeadline(t time.Time) error { d.write = t; return nil }

// A slow upload must still be able to write its response: each read moves
// the write deadline as well as the read deadline.
func TestRollingReaderMovesBothDeadlines(t *testing.T) {
	w := &deadlineRecorder{ResponseRecorder: httptest.NewRecorder()}
	r := rollingReader{r: strings.NewReader("abcd"), rc: http.NewResponseController(w)}
	before := time.Now()
	if _, err := r.Read(make([]byte, 4)); err != nil {
		t.Fatal(err)
	}
	for name, got := range map[string]time.Time{"read": w.read, "write": w.write} {
		if got.Before(before.Add(uploadIdleTimeout)) || got.After(time.Now().Add(uploadIdleTimeout)) {
			t.Errorf("%s deadline = %v, want about %v from now", name, got, uploadIdleTimeout)
		}
	}
}

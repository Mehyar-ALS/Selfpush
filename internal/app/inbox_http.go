package app

import (
	"crypto/rand"
	"encoding/json"
	"errors"
	"html/template"
	"io"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
)

const (
	maxNoteRequestBytes = 128 << 10
	livePingInterval    = 25 * time.Second
	liveWriteTimeout    = 10 * time.Second
	inboxCSP            = "default-src 'none'; style-src 'self'; img-src 'self'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
)

var inboxTemplate = template.Must(template.ParseFS(assets, "web/inbox.html", "web/layout.html"))

func (a *Auth) registerInbox(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/pushes", a.handleCreatePush)
	mux.HandleFunc("GET /api/v1/pushes", a.handleListPushes)
	mux.HandleFunc("GET /api/v1/pushes/{id}", a.handleGetPush)
	mux.HandleFunc("DELETE /api/v1/pushes/{id}", a.handleDeletePush)
	mux.HandleFunc("DELETE /api/v1/pushes", a.handleDeletePushes)
	mux.HandleFunc("POST /inbox/{id}/delete", a.handleDeletePushPage)
	mux.HandleFunc("POST /inbox/clear", a.handleClearPushesPage)
	mux.HandleFunc("GET /api/v1/devices/{id}/waiting", a.handleWaiting)
	mux.HandleFunc("GET /api/v1/events", a.handleEvents)
	mux.HandleFunc("GET /api/v1/live", a.handleLive)
	mux.HandleFunc("GET /inbox", a.handleInboxPage)
	mux.HandleFunc("POST /inbox", a.handleSendNotePage)
	mux.HandleFunc("GET /inbox.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		http.ServeFileFS(w, r, assets, "web/inbox.js")
	})
}

type pushJSON struct {
	ID         string          `json:"id"`
	Type       string          `json:"type"`
	Title      string          `json:"title"`
	Body       string          `json:"body"`
	URL        string          `json:"url,omitempty"`
	File       *fileJSON       `json:"file,omitempty"`
	CreatedAt  time.Time       `json:"created_at"`
	Sender     senderJSON      `json:"sender"`
	Recipients []recipientJSON `json:"recipients"`
}

// senderJSON omits the device fields for web senders and removed devices.
type senderJSON struct {
	Kind       string `json:"kind"`
	DeviceID   string `json:"device_id,omitempty"`
	DeviceName string `json:"device_name,omitempty"`
	// Name is the automation token's name when Kind is "automation".
	Name string `json:"name,omitempty"`
}

type recipientJSON struct {
	DeviceID   string     `json:"device_id"`
	DeviceName string     `json:"device_name"`
	State      string     `json:"state"`
	Attempts   int        `json:"attempts"`
	SentAt     *time.Time `json:"sent_at"`
	FetchedAt  *time.Time `json:"fetched_at"`
	LastError  *string    `json:"last_error"`
}

type eventJSON struct {
	Seq  int64    `json:"seq"`
	Type string   `json:"type"`
	Push pushJSON `json:"push"`
}

func optionalTime(t time.Time) *time.Time {
	if t.IsZero() {
		return nil
	}
	return &t
}

func toSenderJSON(p Push) senderJSON {
	if p.SenderKind == "automation" {
		return senderJSON{Kind: p.SenderKind, Name: p.SenderName}
	}
	return senderJSON{Kind: p.SenderKind, DeviceID: p.SenderDeviceID, DeviceName: p.SenderName}
}

func toPushJSON(p Push) pushJSON {
	out := pushJSON{ID: p.ID, Type: p.Type, Title: p.Title, Body: p.Body, URL: p.URL, File: toFileJSON(p.File), CreatedAt: p.CreatedAt,
		Sender:     toSenderJSON(p),
		Recipients: make([]recipientJSON, len(p.Recipients))}
	for i, r := range p.Recipients {
		out.Recipients[i] = recipientJSON{DeviceID: r.DeviceID, DeviceName: r.DeviceName, State: r.State,
			Attempts: r.Attempts, SentAt: optionalTime(r.SentAt),
			FetchedAt: optionalTime(r.FetchedAt)}
		if r.LastError != "" {
			out.Recipients[i].LastError = &r.LastError
		}
	}
	return out
}

func (a *Auth) rateLimitedSend(w http.ResponseWriter, userID string) bool {
	if a.sendLimit.allow(userID, a.now()) {
		return false
	}
	w.Header().Set("Retry-After", "2")
	return true
}

func (a *Auth) handleCreatePush(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateSender(w, r)
	if p == nil {
		return
	}
	key := r.Header.Get("Idempotency-Key")
	if !validIdempotencyKey(key) {
		writeError(w, http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED",
			"Send an Idempotency-Key header of 1-128 visible ASCII characters")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxNoteRequestBytes)
	var req struct {
		Type       string   `json:"type"`
		Title      string   `json:"title"`
		Body       string   `json:"body"`
		URL        string   `json:"url"`
		UploadID   string   `json:"upload_id"`
		DeviceIDs  []string `json:"device_ids"`
		AllDevices bool     `json:"all_devices"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Send a JSON object with type, title, body, url or upload_id, and recipients")
		return
	}
	in, problem := normalizePush(pushInput{Type: req.Type, Title: req.Title, Body: req.Body, URL: req.URL,
		UploadID: req.UploadID, AllDevices: req.AllDevices, DeviceIDs: req.DeviceIDs})
	if problem != "" {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", problem)
		return
	}
	if a.rateLimitedSend(w, p.user.ID) {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED", "Too many notes; wait and try again")
		return
	}
	push, replayed, err := a.createPush(r.Context(), p, key, in)
	switch {
	case errors.Is(err, errInvalidRecipient):
		writeError(w, http.StatusBadRequest, "INVALID_RECIPIENT", "Every recipient must be an active device of your account")
		return
	case errors.Is(err, errIdempotencyReuse):
		writeError(w, http.StatusUnprocessableEntity, "IDEMPOTENCY_KEY_REUSED",
			"This Idempotency-Key was already used for a different note")
		return
	case errors.Is(err, errUploadNotReady):
		writeError(w, http.StatusConflict, "UPLOAD_NOT_READY",
			"The upload must be your own, completed, and not yet sent or expired")
		return
	case err != nil:
		a.serverError(w, "create push", err)
		return
	}
	w.Header().Set("Location", "/api/v1/pushes/"+push.ID)
	if replayed {
		w.Header().Set("Idempotent-Replayed", "true")
		writeJSON(w, http.StatusOK, toPushJSON(push))
		return
	}
	a.logger.Info("push sent", "user", p.user.Username, "push", push.ID, "type", push.Type, "recipients", len(push.Recipients))
	writeJSON(w, http.StatusCreated, toPushJSON(push))
}

func (a *Auth) handleListPushes(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	limit := defaultPageSize
	if v := r.URL.Query().Get("limit"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > maxPageSize {
			writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "limit must be between 1 and 100")
			return
		}
		limit = n
	}
	pushes, cursor, more, err := a.listPushes(r.Context(), p, r.URL.Query().Get("before"), limit, pushFilter{})
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "before must be the ID of one of your pushes")
		return
	}
	if err != nil {
		a.serverError(w, "list pushes", err)
		return
	}
	out := make([]pushJSON, len(pushes))
	for i, push := range pushes {
		out[i] = toPushJSON(push)
	}
	writeJSON(w, http.StatusOK, map[string]any{"pushes": out, "cursor": cursor, "has_more": more})
}

func (a *Auth) handleGetPush(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	push, err := a.getPush(r.Context(), p, r.PathValue("id"))
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Push not found")
		return
	}
	if err != nil {
		a.serverError(w, "get push", err)
		return
	}
	writeJSON(w, http.StatusOK, toPushJSON(push))
}

// handleWaiting tells a device how many pushes to it it has not fetched yet,
// without fetching them: a phone that is still locked after a reboot uses it
// to say that pushes wait, before it can store or show them.
func (a *Auth) handleWaiting(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	if p.device == nil || p.device.ID != r.PathValue("id") {
		writeError(w, http.StatusForbidden, "FORBIDDEN", "Only the device itself can ask what waits for it")
		return
	}
	n, err := a.waitingPushes(r.Context(), p.user.ID, p.device.ID)
	if err != nil {
		a.serverError(w, "count waiting pushes", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]int{"pushes": n})
}

func (a *Auth) handleEvents(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	cursor, err := strconv.ParseInt(r.URL.Query().Get("cursor"), 10, 64)
	if err != nil || cursor < 0 {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "cursor must be the cursor from a push list or event page")
		return
	}
	events, next, more, err := a.eventsSince(r.Context(), p, cursor, maxPageSize)
	if errors.Is(err, errCursorExpired) {
		writeError(w, http.StatusGone, "CURSOR_EXPIRED", "The cursor expired; reload the push list")
		return
	}
	if err != nil {
		a.serverError(w, "list events", err)
		return
	}
	out := make([]eventJSON, len(events))
	for i, e := range events {
		out[i] = eventJSON{Seq: e.Seq, Type: e.Type, Push: toPushJSON(e.Push)}
	}
	writeJSON(w, http.StatusOK, map[string]any{"events": out, "cursor": next, "has_more": more})
}

// handleLive streams change hints as server-sent events. A hint means "read
// /api/v1/events"; it carries no data, so a dropped stream loses nothing.
func (a *Auth) handleLive(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	var deviceID, sessionHash string
	var token string
	if p.device != nil {
		deviceID = p.device.ID
		token, _ = bearerToken(r)
	} else if c, err := r.Cookie(a.cookieName); err == nil {
		token, sessionHash = c.Value, string(hashSecret(c.Value))
	}
	sub := a.live.subscribe(p.user.ID, deviceID, sessionHash)
	if sub == nil {
		w.Header().Set("Retry-After", "30")
		writeError(w, http.StatusTooManyRequests, "TOO_MANY_STREAMS", "Too many open live connections; close one and try again")
		return
	}
	defer a.live.unsubscribe(sub)
	rc := http.NewResponseController(w)
	// The server read timeout would otherwise end the stream.
	rc.SetReadDeadline(time.Time{})
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)
	write := func(s string) bool {
		rc.SetWriteDeadline(time.Now().Add(liveWriteTimeout))
		if _, err := io.WriteString(w, s); err != nil {
			return false
		}
		return rc.Flush() == nil
	}
	if !write("retry: 5000\n: connected\n\n") {
		return
	}
	ping := time.NewTicker(livePingInterval)
	defer ping.Stop()
	for {
		select {
		case <-r.Context().Done():
			return
		case <-sub.done:
			return
		case <-sub.hint:
			if !write("event: changed\ndata: {}\n\n") {
				return
			}
		case <-ping.C:
			if !a.liveCredentialValid(r, p, token) || !write(": ping\n\n") {
				return
			}
		}
	}
}

// liveCredentialValid rechecks a long-lived stream's credential, so expired
// sessions and revoked devices stop receiving hints.
func (a *Auth) liveCredentialValid(r *http.Request, p *principal, token string) bool {
	if p.device != nil {
		device, _, err := a.deviceForToken(r.Context(), token)
		return err == nil && device != nil
	}
	user, err := a.userForToken(r.Context(), token)
	return err == nil && user != nil
}

func (a *Auth) handlePutPushEndpoint(w http.ResponseWriter, r *http.Request) {
	p := a.selfDevice(w, r)
	if p == nil {
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	var req struct {
		Endpoint string `json:"endpoint"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Send a JSON object with endpoint")
		return
	}
	if problem := pushEndpointProblem(req.Endpoint, a.allowPrivate); problem != "" {
		writeError(w, http.StatusBadRequest, "INVALID_PUSH_ENDPOINT", problem)
		return
	}
	a.updatePushEndpoint(w, r, p, req.Endpoint)
}

func (a *Auth) handleDeletePushEndpoint(w http.ResponseWriter, r *http.Request) {
	if p := a.selfDevice(w, r); p != nil {
		a.updatePushEndpoint(w, r, p, "")
	}
}

// selfDevice admits only the device named in the path, using its own token.
func (a *Auth) selfDevice(w http.ResponseWriter, r *http.Request) *principal {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return nil
	}
	if p.device == nil || p.device.ID != r.PathValue("id") {
		writeError(w, http.StatusForbidden, "FORBIDDEN", "Only the device itself can change its push endpoint")
		return nil
	}
	return p
}

func (a *Auth) updatePushEndpoint(w http.ResponseWriter, r *http.Request, p *principal, endpoint string) {
	err := a.setPushEndpoint(r.Context(), p.user.ID, p.device.ID, endpoint)
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Device not found")
		return
	}
	if err != nil {
		a.serverError(w, "set push endpoint", err)
		return
	}
	a.logger.Info("push endpoint updated", "user", p.user.Username, "device", p.device.ID, "registered", endpoint != "")
	w.WriteHeader(http.StatusNoContent)
}

type inboxPage struct {
	Nav     navView
	Devices []deviceView
	Days    []dayView
	Cursor  int64
	More    bool
	Error   string
	// Show is the chosen filter: "", "web", "automation" or a device ID.
	Show    string
	Filters []filterOption
	// MaxUpload is the file size limit, in bytes and for people.
	MaxUploadBytes int64
	MaxUpload      string
	// Form values are kept when the note is rejected.
	Title, Body, URL, Target, Key, Query string
	// Until is when the page was made: Clear history deletes no push sent after it.
	Until int64
}

// dayView is one day of pushes, newest first.
type dayView struct {
	Name   string
	Pushes []pushView
}

type filterOption struct {
	Value, Label string
}

type pushView struct {
	ID, Title, Body, URL, From string
	// Host is the link's site, shown on its card.
	Host string
	// Sent is the time in UTC; At is the same instant for scripts to show locally.
	Sent, Clock, At string
	Avatar          avatarView
	// File fields are set for file pushes; Preview is set for images.
	FileName, FileSize, FileURL, FileExpires, Preview string
	IsFile, FileExpired                               bool
	Recipients                                        []recipientView
	// Delivery sums up the recipients in a few words; DeliveryState styles
	// its dot like a recipient chip: done, waiting, problem or off.
	Delivery, DeliveryState string
}

// avatarView is the round badge beside a push or device: a colored initial
// for a device, an icon for the website and automations.
type avatarView struct {
	Kind, Initial, Color string
}

type recipientView struct {
	Name, Status, Detail string
	// State styles the chip: done, waiting, problem or off.
	State string
}

// recipientStatus is the status line for one recipient of a push.
func recipientStatus(r Recipient) (status, detail string) {
	switch {
	case !r.FetchedAt.IsZero():
		return "Received by device", ""
	case r.State == deliverySent:
		return "Sent to push service", ""
	case r.State == deliveryPending && r.Attempts > 0:
		return "Retrying", r.LastError
	case r.State == deliveryPending:
		return "Waiting to send", ""
	case r.State == deliveryFailed:
		return "Push failed", r.LastError
	case r.State == deliveryNoEndpoint:
		return "Waiting for the device", ""
	default:
		return "Cancelled (device revoked)", ""
	}
}

// chipState groups recipient statuses for their chips.
func chipState(r Recipient) string {
	switch {
	case !r.FetchedAt.IsZero():
		return "done"
	case r.State == deliveryFailed, r.State == deliveryPending && r.Attempts > 0:
		return "problem"
	case r.State == deliverySent, r.State == deliveryPending, r.State == deliveryNoEndpoint:
		return "waiting"
	default:
		return "off"
	}
}

// deviceAvatar shows a device by its first letter in its chosen color.
func deviceAvatar(name, color string) avatarView {
	initial := "?"
	for _, r := range strings.TrimSpace(name) {
		initial = strings.ToUpper(string(r))
		break
	}
	if !slices.Contains(deviceColors, color) {
		color = deviceColors[0]
	}
	return avatarView{Kind: "device", Initial: initial, Color: color}
}

// dayName names the day of t in loc relative to now.
func dayName(t, now time.Time, loc *time.Location) string {
	y1, m1, d1 := t.In(loc).Date()
	y2, m2, d2 := now.In(loc).Date()
	day, today := time.Date(y1, m1, d1, 0, 0, 0, 0, time.UTC), time.Date(y2, m2, d2, 0, 0, 0, 0, time.UTC)
	switch today.Sub(day) {
	case 0:
		return "Today"
	case 24 * time.Hour:
		return "Yesterday"
	}
	if y1 == y2 {
		return t.In(loc).Format("Monday 2 January")
	}
	return t.In(loc).Format("2 January 2006")
}

// bareLink returns s as a link when it is nothing but one http or https URL,
// so a pasted link is sent as a link.
func bareLink(s string) (string, bool) {
	s = strings.TrimSpace(s)
	if s == "" || strings.ContainsFunc(s, unicode.IsSpace) {
		return "", false
	}
	u, err := url.Parse(s)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return "", false
	}
	return s, true
}

// pushFilter narrows the pushes list like the app's filter: pushes from or
// to one device, from the website, or from automations.
type pushFilter struct {
	Kind, DeviceID string
}

func (f pushFilter) cond() (string, []any) {
	switch f.Kind {
	case "web", "automation":
		return " AND p.sender_kind = ?", []any{f.Kind}
	case "device":
		return ` AND (p.sender_device_id = ? OR EXISTS (
			SELECT 1 FROM push_recipients f WHERE f.push_id = p.id AND f.device_id = ?))`, []any{f.DeviceID, f.DeviceID}
	}
	return "", nil
}

func toPushView(p Push, colors map[string]string, loc *time.Location) pushView {
	v := pushView{ID: p.ID, Title: p.Title, Body: p.Body, URL: p.URL, Sent: dateTime(p.CreatedAt, loc),
		Clock: clock(p.CreatedAt, loc), At: p.CreatedAt.UTC().Format(time.RFC3339)}
	switch {
	case p.SenderKind == "web":
		v.From, v.Avatar = "Website", avatarView{Kind: "web"}
	case p.SenderKind == "automation":
		v.From, v.Avatar = p.SenderName+" (automation)", avatarView{Kind: "automation"}
	case p.SenderName != "":
		v.From, v.Avatar = p.SenderName, deviceAvatar(p.SenderName, colors[p.SenderDeviceID])
	default:
		v.From, v.Avatar = "A removed device", avatarView{Kind: "removed"}
	}
	if u, err := url.Parse(p.URL); err == nil && p.URL != "" {
		v.Host = strings.TrimPrefix(u.Hostname(), "www.")
	}
	if v.Title == "" {
		switch {
		case p.Type == pushTypeFile && p.File != nil:
			v.Title = p.File.Name
		case v.Host != "":
			v.Title = v.Host
		case strings.TrimSpace(p.Body) != "":
			first, rest, _ := strings.Cut(strings.TrimSpace(p.Body), "\n")
			v.Title = strings.TrimSpace(first)
			if runes := []rune(v.Title); len(runes) > 88 {
				v.Title = string(runes[:85]) + "…"
			} else {
				// The heading already shows the first line; the body keeps only the rest.
				v.Body = strings.TrimSpace(rest)
			}
		default:
			v.Title = "Untitled push"
		}
	}
	if f := p.File; f != nil {
		v.IsFile, v.FileName, v.FileSize, v.FileURL = true, f.Name, sizeText(f.Size), attachmentURL(f.ID)
		v.FileExpired, v.FileExpires = f.Expired, dateTime(f.ExpiresAt, loc)
		if !f.Expired && previewable(f.MediaType) {
			v.Preview = previewURL(f.ID)
		}
	}
	for _, r := range p.Recipients {
		status, detail := recipientStatus(r)
		v.Recipients = append(v.Recipients, recipientView{Name: r.DeviceName, Status: status, Detail: detail, State: chipState(r)})
	}
	v.Delivery, v.DeliveryState = deliverySummary(v.Recipients)
	return v
}

// deliverySummary says in a few words how far a push got, for example
// "Received by Pixel 9" or "Received by 1 of 3 devices". A problem outranks
// waiting, and waiting outranks done.
func deliverySummary(rs []recipientView) (text, state string) {
	if len(rs) == 0 {
		return "", ""
	}
	count := map[string]int{}
	for _, r := range rs {
		count[r.State]++
	}
	n := len(rs)
	first := func(state string) string {
		for _, r := range rs {
			if r.State == state {
				return r.Name
			}
		}
		return ""
	}
	switch {
	case count["problem"] == 1:
		return "Problem delivering to " + first("problem"), "problem"
	case count["problem"] > 1:
		return "Problem delivering to " + strconv.Itoa(count["problem"]) + " devices", "problem"
	case count["done"] == n && n == 1:
		return "Received by " + rs[0].Name, "done"
	case count["done"] == n:
		return "Received by all " + strconv.Itoa(n) + " devices", "done"
	case count["off"] == n:
		return "Not delivered: the device was removed", "off"
	case count["done"] > 0:
		return "Received by " + strconv.Itoa(count["done"]) + " of " + strconv.Itoa(n) + " devices", "waiting"
	case n == 1:
		return "Waiting for " + rs[0].Name, "waiting"
	default:
		return "Waiting for " + strconv.Itoa(n) + " devices", "waiting"
	}
}

func (a *Auth) renderInbox(w http.ResponseWriter, r *http.Request, status int, user *User, page inboxPage) {
	if page.Query == "" {
		page.Query = r.URL.Query().Get("q")
	}
	devices, err := a.listDevices(r.Context(), user.ID)
	if err != nil {
		a.serverError(w, "list devices", err)
		return
	}
	page.Filters = []filterOption{{"", "All pushes"}, {"web", "From the website"}, {"automation", "From automations"}}
	colors := map[string]string{}
	var filter pushFilter
	for _, d := range devices {
		colors[d.ID] = d.Color
		page.Devices = append(page.Devices, deviceView{ID: d.ID, Name: d.Name, PushRegistered: d.PushRegistered})
		page.Filters = append(page.Filters, filterOption{d.ID, d.Name})
		if page.Show == d.ID {
			filter = pushFilter{Kind: "device", DeviceID: d.ID}
		}
	}
	switch {
	case page.Show == "web" || page.Show == "automation":
		filter.Kind = page.Show
	case filter.Kind == "":
		page.Show = ""
	}
	p := &principal{user: user}
	pushes, cursor, more, err := a.listPushes(r.Context(), p, "", defaultPageSize, filter)
	if err != nil {
		a.serverError(w, "list pushes", err)
		return
	}
	page.Nav, page.Cursor, page.More = a.nav(r, user, tabPushes), cursor, more
	page.Until = a.now().Unix()
	page.MaxUploadBytes, page.MaxUpload = a.uploadMaxBytes, sizeText(a.uploadMaxBytes)
	now, loc := a.now(), zoneOf(r)
	for _, push := range pushes {
		day := dayName(push.CreatedAt, now, loc)
		if n := len(page.Days); n == 0 || page.Days[n-1].Name != day {
			page.Days = append(page.Days, dayView{Name: day})
		}
		last := &page.Days[len(page.Days)-1]
		last.Pushes = append(last.Pushes, toPushView(push, colors, loc))
	}
	if page.Key == "" {
		page.Key = rand.Text()
	}
	if page.Target == "" {
		page.Target = "all"
	}
	w.Header().Set("Content-Security-Policy", inboxCSP)
	a.render(w, status, inboxTemplate, page)
}

func (a *Auth) handleInboxPage(w http.ResponseWriter, r *http.Request) {
	if user := a.webUser(w, r); user != nil {
		a.renderInbox(w, r, http.StatusOK, user, inboxPage{Show: r.URL.Query().Get("show")})
	}
}

// handleSendNotePage sends a note, link, or file from the web form. The form
// carries an idempotency key, so a resubmitted form does not send twice. A
// rejected file must be chosen again, since browsers never refill file inputs.
func (a *Auth) handleSendNotePage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	fields, upload, err := a.readSendForm(w, r)
	if upload != nil {
		defer os.Remove(upload.tmp)
	}
	if err != nil {
		status, msg := http.StatusBadRequest, "The file did not arrive completely. Choose it and send again."
		switch {
		case errors.Is(err, errNoteTooLong):
			status, msg = http.StatusRequestEntityTooLarge, "The note is too long to send."
		case errors.Is(err, errUploadTooLarge):
			status, msg = http.StatusRequestEntityTooLarge, "The file is too large. Files can be at most "+sizeText(a.uploadMaxBytes)+"."
		case errors.Is(err, errTooManyFiles):
			msg = "Choose one file at a time."
		case errors.Is(err, errServerBusy):
			w.Header().Set("Retry-After", "10")
			status, msg = http.StatusServiceUnavailable, "The server is busy with other files. Choose the file and send again shortly."
		case errors.Is(err, errUploadStorage):
			a.logger.Error("receive web upload", "error", err)
			status, msg = http.StatusInsufficientStorage, "The server could not store the file."
		}
		a.renderInbox(w, r, status, user, inboxPage{Error: msg, Show: r.FormValue("show"), Query: r.FormValue("q")})
		return
	}
	page := inboxPage{Title: fields["title"], Body: fields["body"], URL: fields["url"],
		Target: fields["target"], Key: fields["key"], Show: fields["show"], Query: r.FormValue("q")}
	back := "/inbox"
	params := url.Values{}
	if page.Show != "" {
		params.Set("show", page.Show)
	}
	if page.Query != "" {
		params.Set("q", page.Query)
	}
	if len(params) > 0 {
		back += "?" + params.Encode()
	}
	reject := func(status int, msg string) {
		page.Error = msg
		if upload != nil {
			page.Error += " Choose the file again."
		}
		a.renderInbox(w, r, status, user, page)
	}
	if !validIdempotencyKey(page.Key) {
		page.Key = ""
		reject(http.StatusBadRequest, "The form expired. Check the note and send it again.")
		return
	}
	// A chosen file sends a file and filling in the link field sends a link;
	// the note then becomes optional.
	in := pushInput{Type: pushTypeNote, Title: page.Title, Body: page.Body, AllDevices: page.Target == "all"}
	switch {
	case upload != nil && strings.TrimSpace(page.URL) != "":
		reject(http.StatusUnprocessableEntity, "Send a link or a file, not both.")
		return
	case upload != nil:
		in.Type, in.UploadID = pushTypeFile, newPushID()
	case strings.TrimSpace(page.URL) != "":
		in.Type, in.URL = pushTypeLink, page.URL
	default:
		if link, ok := bareLink(page.Body); ok {
			in.Type, in.URL, in.Body = pushTypeLink, link, ""
		}
	}
	if !in.AllDevices {
		in.DeviceIDs = []string{page.Target}
	}
	in, problem := normalizePush(in)
	if problem != "" {
		reject(http.StatusUnprocessableEntity, problem)
		return
	}
	if a.rateLimitedSend(w, user.ID) {
		reject(http.StatusTooManyRequests, "Too many notes. Wait a moment and send again.")
		return
	}
	p := &principal{user: user}
	if upload != nil {
		// A file gets a new upload ID each time, so a resubmitted form would
		// not match its first send; any reuse of the key is treated as that.
		var sent bool
		if err := a.db.QueryRowContext(r.Context(), `SELECT EXISTS(SELECT 1 FROM idempotency_keys
			WHERE user_id = ? AND operation = ? AND key = ?)`, user.ID, opCreatePush, page.Key).Scan(&sent); err != nil {
			a.serverError(w, "check idempotency key", err)
			return
		}
		if sent {
			http.Redirect(w, r, back, http.StatusSeeOther)
			return
		}
		if err := a.storeWebUpload(r.Context(), user.ID, in.UploadID, upload.tmp, upload.name, upload.mediaType,
			upload.size, upload.sum); err != nil {
			if errors.Is(err, errUploadStorage) {
				a.logger.Error("store web upload", "error", err)
				reject(http.StatusInsufficientStorage, "The server could not store the file.")
				return
			}
			a.serverError(w, "store web upload", err)
			return
		}
	}
	_, _, err = a.createPush(r.Context(), p, page.Key, in)
	if err != nil && upload != nil {
		a.discardUpload(r.Context(), in.UploadID)
	}
	switch {
	case errors.Is(err, errInvalidRecipient):
		reject(http.StatusUnprocessableEntity, "That device is no longer enrolled. Choose another recipient.")
	case errors.Is(err, errIdempotencyReuse):
		page.Key = ""
		reject(http.StatusConflict, "This form was already sent. Check the list below before sending again.")
	case err != nil:
		a.serverError(w, "create push", err)
	default:
		http.Redirect(w, r, back, http.StatusSeeOther)
	}
}

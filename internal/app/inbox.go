package app

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	pushTypeNote         = "note"
	pushTypeLink         = "link"
	pushTypeFile         = "file"
	maxLinkURLLen        = 2048
	maxNoteTitleLen      = 200
	maxNoteBodyLen       = 10000
	maxRecipients        = 64
	maxIdempotencyKeyLen = 128
	defaultPageSize      = 50
	maxPageSize          = 100
	// eventRetention bounds catch-up: a client offline for longer must reload
	// the snapshot. idempotencyRetention outlasts the outbox retry window, so
	// a client retrying a send within it never creates a second note.
	eventRetention       = 30 * 24 * time.Hour
	idempotencyRetention = 7 * 24 * time.Hour
	opCreatePush         = "push.create"
	settingEventsPruned  = "events_pruned_through"
)

const (
	deliveryPending    = "pending"
	deliverySent       = "sent"
	deliveryFailed     = "failed"
	deliveryNoEndpoint = "no_endpoint"
	deliveryCancelled  = "cancelled"
)

const (
	eventPushCreated = "push.created"
	eventPushUpdated = "push.updated"
)

var (
	errInvalidRecipient = errors.New("recipient is not an active device of this account")
	errIdempotencyReuse = errors.New("idempotency key was used for a different request")
	errCursorExpired    = errors.New("event cursor expired")
	errUploadNotReady   = errors.New("upload is not complete or no longer available")
)

// Push is a note, link, or file owned by one user. Recipients are that
// user's devices. URL is set only for links and File only for files.
type Push struct {
	Seq   int64
	ID    string
	Type  string
	Title string
	Body  string
	URL   string
	File  *Attachment
	// SenderKind is "web", "device" or "automation"; SenderDeviceID is empty
	// except for devices not removed since. SenderName is the device's name,
	// or the token's name when it was sent with an automation token.
	SenderKind     string
	SenderDeviceID string
	SenderName     string
	CreatedAt      time.Time
	Recipients     []Recipient
}

// Recipient is the delivery state of one push to one device. SentAt,
// FetchedAt, and OpenedAt are zero until the push service accepts the hint,
// the device fetches the push, or the device reports that its user opened it.
type Recipient struct {
	DeviceID   string
	DeviceName string
	State      string
	Attempts   int
	LastError  string
	SentAt     time.Time
	FetchedAt  time.Time
	OpenedAt   time.Time
}

type pushEvent struct {
	Seq  int64
	Type string
	Push Push
}

type pushInput struct {
	Type       string
	Title      string
	Body       string
	URL        string
	UploadID   string
	AllDevices bool
	DeviceIDs  []string
}

type querier interface {
	QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error)
	QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row
}

func newPushID() string {
	b := make([]byte, 16)
	rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

// normalizePush cleans the input and returns a problem for the sender, or "".
// A note needs a body; a link needs a URL and a file an upload ID, and both
// may add a title and body.
func normalizePush(in pushInput) (pushInput, string) {
	if in.Type != pushTypeNote && in.Type != pushTypeLink && in.Type != pushTypeFile {
		return in, `The type must be "note", "link", or "file".`
	}
	if !utf8.ValidString(in.Title) || !utf8.ValidString(in.Body) || !utf8.ValidString(in.URL) {
		return in, "Title, note, and link must be valid UTF-8 text."
	}
	if in.Type == pushTypeFile {
		if !validUploadID(in.UploadID) {
			return in, "Choose a file to send."
		}
	} else if in.UploadID != "" {
		return in, "Only a file push can have an upload."
	}
	if in.Type == pushTypeLink {
		u, problem := normalizeLinkURL(in.URL)
		if problem != "" {
			return in, problem
		}
		in.URL = u
	} else if in.URL != "" {
		return in, "Only a link can have a URL; send it as a link instead."
	}
	in.Title = strings.Join(strings.Fields(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return ' '
		}
		return r
	}, in.Title)), " ")
	if utf8.RuneCountInString(in.Title) > maxNoteTitleLen {
		return in, "The title can be at most 200 characters."
	}
	in.Body = strings.NewReplacer("\r\n", "\n", "\r", "\n").Replace(in.Body)
	in.Body = strings.Map(func(r rune) rune {
		if r != '\n' && r != '\t' && unicode.IsControl(r) {
			return -1
		}
		return r
	}, in.Body)
	if strings.TrimSpace(in.Body) == "" {
		if in.Type == pushTypeNote {
			return in, "Write a note to send."
		}
		in.Body = ""
	}
	if utf8.RuneCountInString(in.Body) > maxNoteBodyLen {
		return in, "The note can be at most 10000 characters."
	}
	if in.AllDevices == (len(in.DeviceIDs) > 0) {
		return in, "Choose all devices or a list of device IDs."
	}
	ids := slices.Clone(in.DeviceIDs)
	slices.Sort(ids)
	in.DeviceIDs = slices.Compact(ids)
	if len(in.DeviceIDs) > maxRecipients {
		return in, "A note can be addressed to at most 64 devices."
	}
	return in, ""
}

// normalizeLinkURL accepts an absolute http or https URL with a host and no
// credentials, and returns it as Go serializes it, so the stored URL is the
// one that was checked. The server never fetches it.
func normalizeLinkURL(raw string) (string, string) {
	raw = strings.TrimSpace(raw)
	const notAbsolute = "Enter a full link starting with https:// or http://."
	switch {
	case raw == "":
		return "", "Enter a link to send."
	case len(raw) > maxLinkURLLen:
		return "", "The link can be at most 2048 characters."
	case strings.ContainsFunc(raw, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r) || unicode.Is(unicode.Cf, r)
	}):
		return "", "The link cannot contain spaces or control characters."
	}
	u, err := url.Parse(raw)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Opaque != "" || u.Hostname() == "" {
		return "", notAbsolute
	}
	if u.User != nil {
		return "", "The link cannot contain a username or password."
	}
	out := u.String()
	if len(out) > maxLinkURLLen {
		return "", "The link can be at most 2048 characters."
	}
	return out, ""
}

func validIdempotencyKey(key string) bool {
	if key == "" || len(key) > maxIdempotencyKeyLen {
		return false
	}
	for i := range len(key) {
		if key[i] < 0x21 || key[i] > 0x7e {
			return false
		}
	}
	return true
}

// pushHash fingerprints a send for idempotency. URL and Upload are omitted
// when empty so a note hashes exactly as before links and files existed, and
// keys stored by an older release still match their retries.
func pushHash(in pushInput) []byte {
	b, _ := json.Marshal(struct {
		Type, Title, Body string
		All               bool
		Devices           []string
		URL               string `json:",omitempty"`
		Upload            string `json:",omitempty"`
	}{in.Type, in.Title, in.Body, in.AllDevices, in.DeviceIDs, in.URL, in.UploadID})
	sum := sha256.Sum256(b)
	return sum[:]
}

func recordEvent(ctx context.Context, tx *sql.Tx, userID, eventType, pushID string, now time.Time) error {
	_, err := tx.ExecContext(ctx, "INSERT INTO events (user_id, type, push_id, created_at) VALUES (?, ?, ?, ?)",
		userID, eventType, pushID, now.Unix())
	return err
}

// cancelDeliveries cancels the hints still queued for a device.
func cancelDeliveries(ctx context.Context, tx *sql.Tx, userID, deviceID string, now time.Time) (bool, error) {
	rows, err := tx.QueryContext(ctx, `UPDATE push_recipients SET state = 'cancelled', next_attempt_at = NULL
		WHERE device_id = ? AND state = 'pending' RETURNING push_id`, deviceID)
	if err != nil {
		return false, err
	}
	ids, err := scanStrings(rows)
	if err != nil {
		return false, err
	}
	for _, id := range ids {
		if err := recordEvent(ctx, tx, userID, eventPushUpdated, id, now); err != nil {
			return false, err
		}
	}
	return len(ids) > 0, nil
}

func scanStrings(rows *sql.Rows) ([]string, error) {
	defer rows.Close()
	var out []string
	for rows.Next() {
		var s string
		if err := rows.Scan(&s); err != nil {
			return nil, err
		}
		out = append(out, s)
	}
	return out, rows.Err()
}

// createPush stores the note, its recipients, the push.created event, and the
// queued hints in one transaction. A key already used with the same input
// returns the original push with replayed set.
func (a *Auth) createPush(ctx context.Context, p *principal, key string, in pushInput) (push Push, replayed bool, err error) {
	hash := pushHash(in)
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return Push{}, false, err
	}
	defer tx.Rollback()
	var storedHash []byte
	var existing string
	err = tx.QueryRowContext(ctx, `SELECT request_hash, push_id FROM idempotency_keys
		WHERE user_id = ? AND operation = ? AND key = ?`, p.user.ID, opCreatePush, key).Scan(&storedHash, &existing)
	switch {
	case err == nil:
		if !bytes.Equal(storedHash, hash) {
			return Push{}, false, errIdempotencyReuse
		}
		push, err := a.getPushTx(ctx, tx, p, existing)
		return push, true, err
	case !errors.Is(err, sql.ErrNoRows):
		return Push{}, false, err
	}

	type target struct {
		id       string
		endpoint bool
	}
	var targets []target
	if in.AllDevices {
		sender := ""
		if p.device != nil {
			sender = p.device.ID
		}
		rows, err := tx.QueryContext(ctx, `SELECT id, push_endpoint IS NOT NULL FROM devices
			WHERE user_id = ? AND revoked_at IS NULL AND id != ? ORDER BY id`, p.user.ID, sender)
		if err != nil {
			return Push{}, false, err
		}
		for rows.Next() {
			var t target
			if err := rows.Scan(&t.id, &t.endpoint); err != nil {
				rows.Close()
				return Push{}, false, err
			}
			targets = append(targets, t)
		}
		rows.Close()
		if err := rows.Err(); err != nil {
			return Push{}, false, err
		}
	} else {
		for _, id := range in.DeviceIDs {
			t := target{id: id}
			err := tx.QueryRowContext(ctx, `SELECT push_endpoint IS NOT NULL FROM devices
				WHERE id = ? AND user_id = ? AND revoked_at IS NULL`, id, p.user.ID).Scan(&t.endpoint)
			if errors.Is(err, sql.ErrNoRows) {
				return Push{}, false, errInvalidRecipient
			}
			if err != nil {
				return Push{}, false, err
			}
			targets = append(targets, t)
		}
	}

	id := newPushID()
	kind, sender, senderName := "web", any(nil), any(nil)
	switch {
	case p.device != nil:
		kind, sender = "device", p.device.ID
	case p.automation != nil:
		kind, senderName = "automation", p.automation.Name
	}
	link := any(nil)
	if in.Type == pushTypeLink {
		link = in.URL
	}
	attachment := any(nil)
	if in.Type == pushTypeFile {
		res, err := tx.ExecContext(ctx, `UPDATE uploads SET state = 'attached', expires_at = ?
			WHERE id = ? AND user_id = ? AND uploader = ? AND state = 'complete' AND expires_at > ?`,
			now.Add(a.uploadRetention).Unix(), in.UploadID, p.user.ID, p.uploaderID(), now.Unix())
		if err != nil {
			return Push{}, false, err
		}
		if n, err := res.RowsAffected(); err != nil || n != 1 {
			if err == nil {
				err = errUploadNotReady
			}
			return Push{}, false, err
		}
		attachment = in.UploadID
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO pushes (id, user_id, sender_kind, sender_device_id, sender_name, type, title, body, url, attachment_id, created_at)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`, id, p.user.ID, kind, sender, senderName, in.Type, in.Title, in.Body, link, attachment, now.Unix()); err != nil {
		return Push{}, false, err
	}
	queued := false
	for _, t := range targets {
		state, next := deliveryNoEndpoint, any(nil)
		if t.endpoint {
			state, next, queued = deliveryPending, now.Unix(), true
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO push_recipients (push_id, device_id, state, next_attempt_at)
			VALUES (?, ?, ?, ?)`, id, t.id, state, next); err != nil {
			return Push{}, false, err
		}
	}
	if err := recordEvent(ctx, tx, p.user.ID, eventPushCreated, id, now); err != nil {
		return Push{}, false, err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO idempotency_keys (user_id, operation, key, request_hash, push_id, created_at)
		VALUES (?, ?, ?, ?, ?, ?)`, p.user.ID, opCreatePush, key, hash, id, now.Unix()); err != nil {
		return Push{}, false, err
	}
	push, err = a.getPushTx(ctx, tx, p, id)
	if err != nil {
		return Push{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return Push{}, false, err
	}
	a.live.notify(p.user.ID)
	if queued {
		a.wakeOutbox()
	}
	return push, false, nil
}

// visibleTo restricts pushes aliased p to those a device sent or receives;
// web sessions see all of the user's pushes.
func visibleTo(p *principal) (string, []any) {
	if p.device == nil {
		return "p.user_id = ?", []any{p.user.ID}
	}
	return `p.user_id = ? AND (p.sender_device_id = ? OR EXISTS (
		SELECT 1 FROM push_recipients v WHERE v.push_id = p.id AND v.device_id = ?))`,
		[]any{p.user.ID, p.device.ID, p.device.ID}
}

// queryPushes returns pushes matching cond, newest first, with recipients.
func queryPushes(ctx context.Context, q querier, cond string, limit int, args ...any) ([]Push, error) {
	rows, err := q.QueryContext(ctx, `SELECT p.seq, p.id, p.type, p.title, p.body, coalesce(p.url, ''), p.sender_kind,
		coalesce(p.sender_device_id, ''), coalesce(p.sender_name, d.name, ''), p.created_at,
		coalesce(u.id, ''), coalesce(u.file_name, ''), coalesce(u.media_type, ''), coalesce(u.size, 0),
		coalesce(u.sha256, ''), coalesce(u.state, ''), coalesce(u.expires_at, 0)
		FROM pushes p LEFT JOIN devices d ON d.id = p.sender_device_id LEFT JOIN uploads u ON u.id = p.attachment_id
		WHERE `+cond+` ORDER BY p.seq DESC LIMIT ?`, append(args, limit)...)
	if err != nil {
		return nil, err
	}
	var pushes []Push
	index := map[string]int{}
	for rows.Next() {
		var p Push
		var f Attachment
		var created, expires int64
		var state string
		if err := rows.Scan(&p.Seq, &p.ID, &p.Type, &p.Title, &p.Body, &p.URL, &p.SenderKind, &p.SenderDeviceID, &p.SenderName, &created,
			&f.ID, &f.Name, &f.MediaType, &f.Size, &f.SHA256, &state, &expires); err != nil {
			rows.Close()
			return nil, err
		}
		p.CreatedAt = time.Unix(created, 0).UTC()
		if f.ID != "" {
			f.ExpiresAt, f.Expired = time.Unix(expires, 0).UTC(), state == uploadExpired
			p.File = &f
		}
		p.Recipients = []Recipient{}
		index[p.ID] = len(pushes)
		pushes = append(pushes, p)
	}
	rows.Close()
	if err := rows.Err(); err != nil || len(pushes) == 0 {
		return pushes, err
	}
	ids := make([]any, 0, len(pushes))
	for _, p := range pushes {
		ids = append(ids, p.ID)
	}
	rows, err = q.QueryContext(ctx, `SELECT r.push_id, r.device_id, d.name, r.state, r.attempts, coalesce(r.last_error, ''),
		coalesce(r.sent_at, 0), coalesce(r.fetched_at, 0), coalesce(r.opened_at, 0)
		FROM push_recipients r JOIN devices d ON d.id = r.device_id
		WHERE r.push_id IN (?`+strings.Repeat(", ?", len(ids)-1)+`) ORDER BY d.name, d.id`, ids...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var pushID string
		var r Recipient
		var sent, fetched, opened int64
		if err := rows.Scan(&pushID, &r.DeviceID, &r.DeviceName, &r.State, &r.Attempts, &r.LastError, &sent, &fetched, &opened); err != nil {
			return nil, err
		}
		if sent != 0 {
			r.SentAt = time.Unix(sent, 0).UTC()
		}
		if fetched != 0 {
			r.FetchedAt = time.Unix(fetched, 0).UTC()
		}
		if opened != 0 {
			r.OpenedAt = time.Unix(opened, 0).UTC()
		}
		i := index[pushID]
		pushes[i].Recipients = append(pushes[i].Recipients, r)
	}
	return pushes, rows.Err()
}

func (a *Auth) getPushTx(ctx context.Context, q querier, p *principal, id string) (Push, error) {
	cond, args := visibleTo(p)
	pushes, err := queryPushes(ctx, q, cond+" AND p.id = ?", 1, append(args, id)...)
	if err != nil {
		return Push{}, err
	}
	if len(pushes) == 0 {
		return Push{}, errNotFound
	}
	return pushes[0], nil
}

// markOpened records that the push was opened on the recipient device p. The
// first call sets opened_at, and fetched_at if the device never fetched the
// push; repeat calls change nothing. Devices that only sent the push, other
// devices, and other accounts get errNotFound.
func (a *Auth) markOpened(ctx context.Context, p *principal, id string) (Push, error) {
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return Push{}, err
	}
	defer tx.Rollback()
	var opened sql.NullInt64
	err = tx.QueryRowContext(ctx, `SELECT r.opened_at FROM push_recipients r JOIN pushes p ON p.id = r.push_id
		WHERE r.push_id = ? AND r.device_id = ? AND p.user_id = ?`, id, p.device.ID, p.user.ID).Scan(&opened)
	if errors.Is(err, sql.ErrNoRows) {
		return Push{}, errNotFound
	}
	if err != nil {
		return Push{}, err
	}
	if opened.Valid {
		return a.getPushTx(ctx, tx, p, id)
	}
	if _, err := tx.ExecContext(ctx, `UPDATE push_recipients SET opened_at = ?, fetched_at = coalesce(fetched_at, ?)
		WHERE push_id = ? AND device_id = ?`, now.Unix(), now.Unix(), id, p.device.ID); err != nil {
		return Push{}, err
	}
	if err := recordEvent(ctx, tx, p.user.ID, eventPushUpdated, id, now); err != nil {
		return Push{}, err
	}
	push, err := a.getPushTx(ctx, tx, p, id)
	if err != nil {
		return Push{}, err
	}
	if err := tx.Commit(); err != nil {
		return Push{}, err
	}
	a.live.notify(p.user.ID)
	return push, nil
}

// getPush returns a push visible to p. The first fetch by a recipient device
// records fetched_at, which the sender sees as delivered.
func (a *Auth) getPush(ctx context.Context, p *principal, id string) (Push, error) {
	if p.device == nil {
		return a.getPushTx(ctx, a.db, p, id)
	}
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return Push{}, err
	}
	defer tx.Rollback()
	push, err := a.getPushTx(ctx, tx, p, id)
	if err != nil {
		return Push{}, err
	}
	res, err := tx.ExecContext(ctx, `UPDATE push_recipients SET fetched_at = ?
		WHERE push_id = ? AND device_id = ? AND fetched_at IS NULL`, now.Unix(), id, p.device.ID)
	if err != nil {
		return Push{}, err
	}
	if n, err := res.RowsAffected(); err != nil || n == 0 {
		return push, err
	}
	if err := recordEvent(ctx, tx, p.user.ID, eventPushUpdated, id, now); err != nil {
		return Push{}, err
	}
	if push, err = a.getPushTx(ctx, tx, p, id); err != nil {
		return Push{}, err
	}
	if err := tx.Commit(); err != nil {
		return Push{}, err
	}
	a.live.notify(p.user.ID)
	return push, nil
}

func lastEventSeq(ctx context.Context, q querier) (int64, error) {
	var seq int64
	err := q.QueryRowContext(ctx, "SELECT coalesce((SELECT seq FROM sqlite_sequence WHERE name = 'events'), 0)").Scan(&seq)
	return seq, err
}

// listPushes returns a page of pushes, newest first, and the event cursor
// read in the same transaction, so catching up from it misses nothing.
func (a *Auth) listPushes(ctx context.Context, p *principal, before string, limit int, f pushFilter) ([]Push, int64, bool, error) {
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, 0, false, err
	}
	defer tx.Rollback()
	cond, args := visibleTo(p)
	extra, extraArgs := f.cond()
	cond, args = cond+extra, append(args, extraArgs...)
	if before != "" {
		var seq int64
		err := tx.QueryRowContext(ctx, "SELECT seq FROM pushes WHERE id = ? AND user_id = ?", before, p.user.ID).Scan(&seq)
		if errors.Is(err, sql.ErrNoRows) {
			return nil, 0, false, errNotFound
		}
		if err != nil {
			return nil, 0, false, err
		}
		cond, args = cond+" AND p.seq < ?", append(args, seq)
	}
	pushes, err := queryPushes(ctx, tx, cond, limit+1, args...)
	if err != nil {
		return nil, 0, false, err
	}
	cursor, err := lastEventSeq(ctx, tx)
	if err != nil {
		return nil, 0, false, err
	}
	more := len(pushes) > limit
	if more {
		pushes = pushes[:limit]
	}
	return pushes, cursor, more, tx.Commit()
}

// eventsSince returns events after cursor with the current state of each
// push. A cursor from before the retained events, or from a newer database,
// returns errCursorExpired and the client must reload the snapshot.
func (a *Auth) eventsSince(ctx context.Context, p *principal, cursor int64, limit int) ([]pushEvent, int64, bool, error) {
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, 0, false, err
	}
	defer tx.Rollback()
	var pruned int64
	var value string
	err = tx.QueryRowContext(ctx, "SELECT value FROM settings WHERE key = ?", settingEventsPruned).Scan(&value)
	switch {
	case err == nil:
		if pruned, err = strconv.ParseInt(value, 10, 64); err != nil {
			return nil, 0, false, err
		}
	case !errors.Is(err, sql.ErrNoRows):
		return nil, 0, false, err
	}
	last, err := lastEventSeq(ctx, tx)
	if err != nil {
		return nil, 0, false, err
	}
	if cursor < pruned || cursor > last {
		return nil, 0, false, errCursorExpired
	}
	cond, args := visibleTo(p)
	rows, err := tx.QueryContext(ctx, `SELECT e.seq, e.type, e.push_id FROM events e JOIN pushes p ON p.id = e.push_id
		WHERE e.seq > ? AND e.user_id = ? AND `+cond+` ORDER BY e.seq LIMIT ?`,
		append(append([]any{cursor, p.user.ID}, args...), limit+1)...)
	if err != nil {
		return nil, 0, false, err
	}
	var events []pushEvent
	for rows.Next() {
		var e pushEvent
		if err := rows.Scan(&e.Seq, &e.Type, &e.Push.ID); err != nil {
			rows.Close()
			return nil, 0, false, err
		}
		events = append(events, e)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return nil, 0, false, err
	}
	more := len(events) > limit
	next := last
	if more {
		events = events[:limit]
		next = events[len(events)-1].Seq
	}
	var ids []any
	seen := map[string]bool{}
	for _, e := range events {
		if !seen[e.Push.ID] {
			seen[e.Push.ID] = true
			ids = append(ids, e.Push.ID)
		}
	}
	if len(ids) > 0 {
		pushes, err := queryPushes(ctx, tx, "p.id IN (?"+strings.Repeat(", ?", len(ids)-1)+")", len(ids), ids...)
		if err != nil {
			return nil, 0, false, err
		}
		byID := make(map[string]Push, len(pushes))
		for _, push := range pushes {
			byID[push.ID] = push
		}
		for i := range events {
			events[i].Push = byID[events[i].Push.ID]
		}
	}
	return events, next, more, tx.Commit()
}

// setPushEndpoint stores or, when endpoint is empty, clears a device's
// UnifiedPush endpoint.
func (a *Auth) setPushEndpoint(ctx context.Context, userID, deviceID, endpoint string) error {
	var value any
	if endpoint != "" {
		value = endpoint
	}
	res, err := a.db.ExecContext(ctx, `UPDATE devices SET push_endpoint = ?
		WHERE id = ? AND user_id = ? AND revoked_at IS NULL`, value, deviceID, userID)
	if err != nil {
		return err
	}
	if n, err := res.RowsAffected(); err != nil || n == 0 {
		if err == nil {
			err = errNotFound
		}
		return err
	}
	return nil
}

// pruneInbox removes expired events and idempotency keys. It records the
// newest removed event so older cursors are reported as expired.
func (a *Auth) pruneInbox(ctx context.Context) error {
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var through sql.NullInt64
	if err := tx.QueryRowContext(ctx, "SELECT max(seq) FROM events WHERE created_at <= ?",
		now.Add(-eventRetention).Unix()).Scan(&through); err != nil {
		return err
	}
	if through.Valid {
		if _, err := tx.ExecContext(ctx, "DELETE FROM events WHERE seq <= ?", through.Int64); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO settings (key, value) VALUES (?, ?)
			ON CONFLICT (key) DO UPDATE SET value = excluded.value`, settingEventsPruned, strconv.FormatInt(through.Int64, 10)); err != nil {
			return err
		}
	}
	if _, err := tx.ExecContext(ctx, "DELETE FROM idempotency_keys WHERE created_at <= ?",
		now.Add(-idempotencyRetention).Unix()); err != nil {
		return err
	}
	return tx.Commit()
}

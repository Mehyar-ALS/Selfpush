package app

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"html/template"
	"net/url"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"rsc.io/qr"
)

const (
	enrollmentLifetime     = 10 * time.Minute
	enrollmentRetention    = 24 * time.Hour
	revokedDeviceRetention = 30 * 24 * time.Hour
	deviceTouchInterval    = time.Hour
	maxDeviceNameLen       = 64
	maxSecretLen           = 128
	// enrollmentScheme is the deep-link scheme the Android app registers.
	// Another installed app could claim it too, so the app shows the server
	// and requires a tap before redeeming a key.
	enrollmentScheme = "selfpush"
)

var (
	errNotFound            = errors.New("not found")
	errDeviceRevoked       = errors.New("device credential revoked")
	errAccountDisabled     = errors.New("account disabled")
	errEnrollmentInvalid   = errors.New("enrollment key not recognized")
	errEnrollmentExpired   = errors.New("enrollment key expired")
	errEnrollmentCancelled = errors.New("enrollment key cancelled")
	errEnrollmentUsed      = errors.New("enrollment key already used")
)

type Device struct {
	ID         string
	Name       string
	CreatedAt  time.Time
	LastSeenAt time.Time
	// PushRegistered reports whether the device has a UnifiedPush endpoint.
	PushRegistered bool
	// Color is the one of deviceColors the account's devices show this
	// device in, or empty when none was chosen.
	Color string
	// Settings is what the device last reported of its own choices, or nil
	// until it reports them.
	Settings *DeviceSettings
}

// DeviceSettings is a device's summary of choices it keeps end-to-end
// encrypted: the server stores it only so the website can show it.
type DeviceSettings struct {
	// Mirror is set while the device sends its notifications, from MirrorApps apps.
	Mirror     bool `json:"mirror"`
	MirrorApps int  `json:"mirror_apps"`
	// ReceiveMirrored is set while it shows notifications other devices mirror.
	ReceiveMirrored bool `json:"receive_mirrored"`
	// ShareSMS is set while it shares its text messages.
	ShareSMS bool `json:"share_sms"`
}

// maxMirrorApps bounds the app count a device can report.
const maxMirrorApps = 10000

// deviceColors are the colors a device can be given, by the names the apps use.
var deviceColors = []string{"emerald", "blue", "purple", "pink", "red", "orange", "gold", "teal", "slate"}

type Enrollment struct {
	ID        string
	CreatedAt time.Time
	ExpiresAt time.Time
}

func hashSecret(secret string) []byte {
	sum := sha256.Sum256([]byte(secret))
	return sum[:]
}

// cleanDeviceName removes control and formatting characters (including
// bidirectional overrides) and collapses whitespace.
func cleanDeviceName(name string) (string, bool) {
	name = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return ' '
		}
		return r
	}, strings.ToValidUTF8(name, ""))
	name = strings.Join(strings.Fields(name), " ")
	n := utf8.RuneCountInString(name)
	return name, n >= 1 && n <= maxDeviceNameLen
}

// createEnrollment issues a single-use key for userID and cancels any key
// still pending for that user. It returns the key in display groups.
func (a *Auth) createEnrollment(ctx context.Context, userID string) (Enrollment, string, error) {
	now := a.now()
	key, grouped := newCode()
	e := Enrollment{ID: rand.Text(), CreatedAt: now, ExpiresAt: now.Add(enrollmentLifetime)}
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return Enrollment{}, "", err
	}
	defer tx.Rollback()
	steps := []struct {
		query string
		args  []any
	}{
		{"DELETE FROM enrollments WHERE expires_at <= ?", []any{now.Add(-enrollmentRetention).Unix()}},
		{"DELETE FROM devices WHERE revoked_at <= ?", []any{now.Add(-revokedDeviceRetention).Unix()}},
		{`UPDATE enrollments SET cancelled_at = ?
			WHERE user_id = ? AND consumed_at IS NULL AND cancelled_at IS NULL AND expires_at > ?`,
			[]any{now.Unix(), userID, now.Unix()}},
		{"INSERT INTO enrollments (id, user_id, key_hash, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
			[]any{e.ID, userID, hashSecret(key), now.Unix(), e.ExpiresAt.Unix()}},
	}
	for _, s := range steps {
		if _, err := tx.ExecContext(ctx, s.query, s.args...); err != nil {
			return Enrollment{}, "", err
		}
	}
	return e, grouped, tx.Commit()
}

func (a *Auth) pendingEnrollment(ctx context.Context, userID string) (*Enrollment, error) {
	var e Enrollment
	var created, expires int64
	err := a.db.QueryRowContext(ctx, `SELECT id, created_at, expires_at FROM enrollments
		WHERE user_id = ? AND consumed_at IS NULL AND cancelled_at IS NULL AND expires_at > ?
		ORDER BY created_at DESC LIMIT 1`, userID, a.now().Unix()).Scan(&e.ID, &created, &expires)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	e.CreatedAt, e.ExpiresAt = time.Unix(created, 0), time.Unix(expires, 0)
	return &e, nil
}

// cancelEnrollment is idempotent for keys that are cancelled or expired.
func (a *Auth) cancelEnrollment(ctx context.Context, userID, id string) error {
	res, err := a.db.ExecContext(ctx, `UPDATE enrollments SET cancelled_at = ?
		WHERE id = ? AND user_id = ? AND consumed_at IS NULL AND cancelled_at IS NULL`, a.now().Unix(), id, userID)
	if err != nil {
		return err
	}
	if n, err := res.RowsAffected(); err != nil || n == 1 {
		return err
	}
	var consumed sql.NullInt64
	err = a.db.QueryRowContext(ctx, "SELECT consumed_at FROM enrollments WHERE id = ? AND user_id = ?", id, userID).Scan(&consumed)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return errNotFound
	case err != nil:
		return err
	case consumed.Valid:
		return errEnrollmentUsed
	}
	return nil
}

// exchangeEnrollment atomically consumes key and creates the device. The
// returned token is the device's bearer credential; only its hash is stored.
func (a *Auth) exchangeEnrollment(ctx context.Context, key, name string) (Device, string, *User, error) {
	key = normalizeCode(key)
	if key == "" || len(key) > maxSecretLen {
		return Device{}, "", nil, errEnrollmentInvalid
	}
	keyHash := hashSecret(key)
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return Device{}, "", nil, err
	}
	defer tx.Rollback()
	var enrollmentID string
	var user User
	err = tx.QueryRowContext(ctx, `UPDATE enrollments SET consumed_at = ?
		WHERE key_hash = ? AND consumed_at IS NULL AND cancelled_at IS NULL AND expires_at > ?
		AND user_id IN (SELECT id FROM users WHERE disabled_at IS NULL)
		RETURNING id, user_id`, now.Unix(), keyHash, now.Unix()).Scan(&enrollmentID, &user.ID)
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, "", nil, enrollmentFailure(ctx, tx, keyHash)
	}
	if err != nil {
		return Device{}, "", nil, err
	}
	if err := tx.QueryRowContext(ctx, "SELECT username, is_admin FROM users WHERE id = ?", user.ID).
		Scan(&user.Username, &user.IsAdmin); err != nil {
		return Device{}, "", nil, err
	}
	device := Device{ID: rand.Text(), Name: name, CreatedAt: now, LastSeenAt: now}
	token := rand.Text()
	if _, err := tx.ExecContext(ctx, `INSERT INTO devices (id, user_id, name, token_hash, created_at, last_seen_at)
		VALUES (?, ?, ?, ?, ?, ?)`, device.ID, user.ID, name, hashSecret(token), now.Unix(), now.Unix()); err != nil {
		return Device{}, "", nil, err
	}
	if _, err := tx.ExecContext(ctx, "UPDATE enrollments SET device_id = ? WHERE id = ?", device.ID, enrollmentID); err != nil {
		return Device{}, "", nil, err
	}
	if err := tx.Commit(); err != nil {
		return Device{}, "", nil, err
	}
	return device, token, &user, nil
}

func enrollmentFailure(ctx context.Context, tx *sql.Tx, keyHash []byte) error {
	var consumed, cancelled sql.NullInt64
	err := tx.QueryRowContext(ctx, "SELECT consumed_at, cancelled_at FROM enrollments WHERE key_hash = ?", keyHash).
		Scan(&consumed, &cancelled)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return errEnrollmentInvalid
	case err != nil:
		return err
	case consumed.Valid:
		return errEnrollmentUsed
	case cancelled.Valid:
		return errEnrollmentCancelled
	}
	return errEnrollmentExpired
}

// deviceForToken returns nil for unknown tokens, errDeviceRevoked for revoked
// ones, and errAccountDisabled while the owner's account is disabled. A
// disabled account's devices are not revoked and work again once enabled.
func (a *Auth) deviceForToken(ctx context.Context, token string) (*Device, *User, error) {
	if token == "" || len(token) > maxSecretLen {
		return nil, nil, nil
	}
	tokenHash := hashSecret(token)
	var d Device
	var u User
	var created, lastSeen int64
	var revoked, disabled sql.NullInt64
	err := a.db.QueryRowContext(ctx, `SELECT d.id, d.name, d.created_at, d.last_seen_at, d.push_endpoint IS NOT NULL,
		d.revoked_at, u.id, u.username, u.is_admin, u.disabled_at
		FROM devices d JOIN users u ON u.id = d.user_id WHERE d.token_hash = ?`, tokenHash).
		Scan(&d.ID, &d.Name, &created, &lastSeen, &d.PushRegistered, &revoked, &u.ID, &u.Username, &u.IsAdmin, &disabled)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil, nil
	}
	if err != nil {
		return nil, nil, err
	}
	if revoked.Valid {
		return nil, nil, errDeviceRevoked
	}
	if disabled.Valid {
		return nil, nil, errAccountDisabled
	}
	now := a.now()
	d.CreatedAt, d.LastSeenAt = time.Unix(created, 0), time.Unix(lastSeen, 0)
	if now.Sub(d.LastSeenAt) >= deviceTouchInterval {
		if _, err := a.db.ExecContext(ctx, "UPDATE devices SET last_seen_at = ? WHERE id = ?", now.Unix(), d.ID); err != nil {
			return nil, nil, err
		}
		d.LastSeenAt = time.Unix(now.Unix(), 0)
	}
	return &d, &u, nil
}

const deviceColumns = "id, name, created_at, last_seen_at, push_endpoint IS NOT NULL, coalesce(color, ''), coalesce(settings, '')"

func scanDevice(row interface{ Scan(...any) error }) (Device, error) {
	var d Device
	var created, lastSeen int64
	var settings string
	err := row.Scan(&d.ID, &d.Name, &created, &lastSeen, &d.PushRegistered, &d.Color, &settings)
	d.CreatedAt, d.LastSeenAt = time.Unix(created, 0), time.Unix(lastSeen, 0)
	if settings != "" {
		var s DeviceSettings
		// The server wrote it, so it parses; a broken row only hides the summary.
		if json.Unmarshal([]byte(settings), &s) == nil {
			d.Settings = &s
		}
	}
	return d, err
}

func (a *Auth) listDevices(ctx context.Context, userID string) ([]Device, error) {
	rows, err := a.db.QueryContext(ctx, "SELECT "+deviceColumns+
		" FROM devices WHERE user_id = ? AND revoked_at IS NULL ORDER BY created_at, id", userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	devices := []Device{}
	for rows.Next() {
		d, err := scanDevice(rows)
		if err != nil {
			return nil, err
		}
		devices = append(devices, d)
	}
	return devices, rows.Err()
}

func (a *Auth) getDevice(ctx context.Context, userID, id string) (Device, error) {
	d, err := scanDevice(a.db.QueryRowContext(ctx, "SELECT "+deviceColumns+
		" FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL", id, userID))
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, errNotFound
	}
	return d, err
}

// setDeviceColor gives one of the user's devices a color from deviceColors.
func (a *Auth) setDeviceColor(ctx context.Context, userID, id, color string) error {
	res, err := a.db.ExecContext(ctx, `UPDATE devices SET color = ?
		WHERE id = ? AND user_id = ? AND revoked_at IS NULL`, color, id, userID)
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

// setDeviceSettings stores the settings summary device id reports of itself.
func (a *Auth) setDeviceSettings(ctx context.Context, userID, id string, s DeviceSettings) error {
	raw, err := json.Marshal(s)
	if err != nil {
		return err
	}
	res, err := a.db.ExecContext(ctx, `UPDATE devices SET settings = ?
		WHERE id = ? AND user_id = ? AND revoked_at IS NULL`, string(raw), id, userID)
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

// revokeDevice is idempotent for devices that are already revoked. Revoked
// rows keep their token hash so clients get an explicit DEVICE_REVOKED error.
// Queued push hints to the device are cancelled and its live streams closed.
func (a *Auth) revokeDevice(ctx context.Context, userID, id string) error {
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	ids, cancelled, err := a.revokeDevicesTx(ctx, tx, userID, id)
	if err != nil {
		return err
	}
	if len(ids) == 0 {
		return errNotFound
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	a.afterRevoke(userID, ids, cancelled)
	return nil
}

// revokeDevicesTx revokes the user's device id, or all of the user's active
// devices when id is empty, and cancels their queued hints. It returns the
// revoked IDs; the caller commits and then calls afterRevoke.
func (a *Auth) revokeDevicesTx(ctx context.Context, tx *sql.Tx, userID, id string) ([]string, bool, error) {
	now := a.now()
	query, args := `UPDATE devices SET revoked_at = coalesce(revoked_at, ?), push_endpoint = NULL
		WHERE id = ? AND user_id = ? RETURNING id`, []any{now.Unix(), id, userID}
	if id == "" {
		query, args = `UPDATE devices SET revoked_at = ?, push_endpoint = NULL
			WHERE user_id = ? AND revoked_at IS NULL RETURNING id`, []any{now.Unix(), userID}
	}
	rows, err := tx.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, false, err
	}
	ids, err := scanStrings(rows)
	if err != nil {
		return nil, false, err
	}
	cancelled := false
	for _, deviceID := range ids {
		for _, query := range []string{
			"DELETE FROM device_crypto_keys WHERE device_id = ?",
			"DELETE FROM device_vouches WHERE subject_device_id = ?1 OR voucher_device_id = ?1",
			"DELETE FROM pairing_messages WHERE sender_device_id = ?1 OR recipient_device_id = ?1",
			"DELETE FROM envelopes WHERE sender_device_id = ?1 OR recipient_device_id = ?1",
			"DELETE FROM envelope_sends WHERE sender_device_id = ?1",
		} {
			if _, err := tx.ExecContext(ctx, query, deviceID); err != nil {
				return nil, false, err
			}
		}
		c, err := cancelDeliveries(ctx, tx, userID, deviceID, now)
		if err != nil {
			return nil, false, err
		}
		cancelled = cancelled || c
	}
	return ids, cancelled, nil
}

// afterRevoke closes the revoked devices' live streams once committed.
func (a *Auth) afterRevoke(userID string, ids []string, cancelled bool) {
	for _, id := range ids {
		a.live.closeDevice(id)
	}
	if cancelled {
		a.live.notify(userID)
	}
}

func (a *Auth) enrollmentURI(key string) string {
	q := url.Values{"server": {a.publicURL}, "key": {normalizeCode(key)}}
	return (&url.URL{Scheme: enrollmentScheme, Host: "enroll", RawQuery: q.Encode()}).String()
}

// qrSVG renders text as an inline SVG QR code with dark modules on a light
// background, as scanners expect, regardless of the page's color scheme.
func qrSVG(text string) (template.HTML, error) {
	code, err := qr.Encode(text, qr.M)
	if err != nil {
		return "", err
	}
	const quiet = 4
	side := code.Size + 2*quiet
	var b strings.Builder
	fmt.Fprintf(&b, `<svg xmlns="http://www.w3.org/2000/svg" class="qr" viewBox="0 0 %d %d" role="img" aria-label="QR code containing the server address and enrollment key" shape-rendering="crispEdges"><rect width="%d" height="%d" fill="#fff"/><path fill="#000" d="`,
		side, side, side, side)
	for y := range code.Size {
		for x := 0; x < code.Size; {
			if !code.Black(x, y) {
				x++
				continue
			}
			run := 1
			for x+run < code.Size && code.Black(x+run, y) {
				run++
			}
			fmt.Fprintf(&b, "M%d %dh%dv1h-%dz", x+quiet, y+quiet, run, run)
			x += run
		}
	}
	b.WriteString(`"/></svg>`)
	return template.HTML(b.String()), nil
}

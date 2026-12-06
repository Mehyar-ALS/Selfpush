package app

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"io"
	"mime"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	uploadReserved = "reserved"
	uploadUploaded = "uploaded"
	uploadComplete = "complete"
	uploadAttached = "attached"
	uploadExpired  = "expired"

	defaultUploadMaxBytes  = 100 << 20
	defaultUploadRetention = 30 * 24 * time.Hour
	// uploadReservationTTL bounds how long an upload may stay unattached.
	uploadReservationTTL = 24 * time.Hour
	maxPendingUploads    = 16
	maxFileNameLen       = 255
	maxMediaTypeLen      = 255
	// uploadIdleTimeout ends a transfer that stops moving; the server-wide
	// read and write timeouts are too short for large files.
	uploadIdleTimeout = time.Minute
	// Temporary files untouched this long belong to failed transfers.
	uploadTempMaxAge = time.Hour
	maxUploadSlots   = 4
	maxDownloadSlots = 16
	uploadTempPrefix = ".upload-"
)

var (
	errUploadTooLarge    = errors.New("file is larger than allowed")
	errSizeMismatch      = errors.New("content length differs from the reserved size")
	errUploadIncomplete  = errors.New("upload ended before the declared size")
	errUploadStorage     = errors.New("upload could not be stored")
	errUploadState       = errors.New("upload is not in the required state")
	errUploadExpired     = errors.New("upload or attachment expired")
	errTooManyUploads    = errors.New("too many pending uploads")
	errChecksumMismatch  = errors.New("checksum does not match the uploaded content")
	errUploadInProgress  = errors.New("another transfer of this upload is running")
	errAttachmentMissing = errors.New("attachment content is no longer stored")
)

// Attachment is the file of a file push. Expired is set once its content was
// deleted at the end of retention.
type Attachment struct {
	ID        string
	Name      string
	MediaType string
	Size      int64
	SHA256    string
	ExpiresAt time.Time
	Expired   bool
}

// Upload is a file transfer before or after it is attached to a push.
type Upload struct {
	Attachment
	State string
}

// uploaderID is who creates and transfers an upload: the device ID,
// "automation:" and the token ID for an automation token, or "" for the web.
func (p *principal) uploaderID() string {
	switch {
	case p.device != nil:
		return p.device.ID
	case p.automation != nil:
		return "automation:" + p.automation.ID
	default:
		return ""
	}
}

// validUploadID matches the IDs newPushID makes, so names in the attachments
// directory that cannot be uploads are never treated as one.
func validUploadID(id string) bool {
	if len(id) != 22 {
		return false
	}
	for i := range len(id) {
		c := id[i]
		if !('a' <= c && c <= 'z' || 'A' <= c && c <= 'Z' || '0' <= c && c <= '9' || c == '-' || c == '_') {
			return false
		}
	}
	return true
}

// sanitizeFileName keeps only the base name and removes control and format
// characters, so the name is safe to show and to offer as a download name.
func sanitizeFileName(name string) (string, string) {
	if !utf8.ValidString(name) {
		return "", "The file name must be valid UTF-8 text."
	}
	if i := strings.LastIndexAny(name, `/\`); i >= 0 {
		name = name[i+1:]
	}
	name = strings.TrimSpace(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return -1
		}
		return r
	}, name))
	if name == "" || name == "." || name == ".." {
		name = "file"
	}
	if utf8.RuneCountInString(name) > maxFileNameLen {
		return "", "The file name can be at most 255 characters."
	}
	return name, ""
}

// normalizeMediaType returns the type without parameters, or the generic
// binary type when it is missing or malformed. It is advisory only: downloads
// are always served as application/octet-stream.
func normalizeMediaType(s string) string {
	t, _, err := mime.ParseMediaType(s)
	if err != nil || len(t) > maxMediaTypeLen || !strings.Contains(t, "/") {
		return "application/octet-stream"
	}
	return t
}

func (a *Auth) attachmentPath(id string) string {
	return filepath.Join(a.attachDir, id)
}

func (a *Auth) lockUpload(id string) bool {
	a.uploadMu.Lock()
	defer a.uploadMu.Unlock()
	if a.activeUploads[id] {
		return false
	}
	a.activeUploads[id] = true
	return true
}

func (a *Auth) unlockUpload(id string) {
	a.uploadMu.Lock()
	delete(a.activeUploads, id)
	a.uploadMu.Unlock()
}

// reserveUpload records a file the caller will transfer next.
func (a *Auth) reserveUpload(ctx context.Context, p *principal, name, mediaType string, size int64) (Upload, error) {
	if size > a.uploadMaxBytes {
		return Upload{}, errUploadTooLarge
	}
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return Upload{}, err
	}
	defer tx.Rollback()
	var pending int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM uploads
		WHERE user_id = ? AND state IN ('reserved', 'uploaded', 'complete') AND expires_at > ?`,
		p.user.ID, now.Unix()).Scan(&pending); err != nil {
		return Upload{}, err
	}
	if pending >= maxPendingUploads {
		return Upload{}, errTooManyUploads
	}
	u := Upload{Attachment: Attachment{ID: newPushID(), Name: name, MediaType: mediaType, Size: size,
		ExpiresAt: time.Unix(now.Add(uploadReservationTTL).Unix(), 0).UTC()}, State: uploadReserved}
	if _, err := tx.ExecContext(ctx, `INSERT INTO uploads (id, user_id, uploader, file_name, media_type, size, state, created_at, expires_at)
		VALUES (?, ?, ?, ?, ?, ?, 'reserved', ?, ?)`, u.ID, p.user.ID, p.uploaderID(), name, mediaType, size,
		now.Unix(), u.ExpiresAt.Unix()); err != nil {
		return Upload{}, err
	}
	return u, tx.Commit()
}

// getUpload returns an upload the caller created. Uploads of other accounts
// and other devices are errNotFound; unattached uploads past their
// reservation are errUploadExpired.
func (a *Auth) getUpload(ctx context.Context, q querier, p *principal, id string) (Upload, error) {
	var u Upload
	var sum sql.NullString
	var expires int64
	err := q.QueryRowContext(ctx, `SELECT id, file_name, media_type, size, sha256, state, expires_at FROM uploads
		WHERE id = ? AND user_id = ? AND uploader = ?`, id, p.user.ID, p.uploaderID()).
		Scan(&u.ID, &u.Name, &u.MediaType, &u.Size, &sum, &u.State, &expires)
	if errors.Is(err, sql.ErrNoRows) {
		return Upload{}, errNotFound
	}
	if err != nil {
		return Upload{}, err
	}
	u.SHA256, u.ExpiresAt, u.Expired = sum.String, time.Unix(expires, 0).UTC(), u.State == uploadExpired
	if u.State != uploadAttached && !a.now().Before(u.ExpiresAt) {
		return Upload{}, errUploadExpired
	}
	return u, nil
}

// receiveFile streams src into a new temporary file in the attachments
// directory, failing with errUploadTooLarge past max bytes. On success the
// file is synced and closed; on failure it is removed.
func (a *Auth) receiveFile(src io.Reader, max int64) (path string, size int64, sum string, err error) {
	f, err := os.CreateTemp(a.attachDir, uploadTempPrefix+"*")
	if err != nil {
		return "", 0, "", errors.Join(errUploadStorage, err)
	}
	defer func() {
		if err != nil {
			f.Close()
			os.Remove(f.Name())
		}
	}()
	h := sha256.New()
	buf := make([]byte, 64<<10)
	for {
		n, rerr := src.Read(buf)
		if n > 0 {
			if size+int64(n) > max {
				return "", 0, "", errUploadTooLarge
			}
			if _, werr := f.Write(buf[:n]); werr != nil {
				return "", 0, "", errors.Join(errUploadStorage, werr)
			}
			h.Write(buf[:n])
			size += int64(n)
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			if _, ok := errors.AsType[*http.MaxBytesError](rerr); ok {
				return "", 0, "", errUploadTooLarge
			}
			return "", 0, "", errors.Join(errUploadIncomplete, rerr)
		}
	}
	if err := f.Sync(); err != nil {
		return "", 0, "", errors.Join(errUploadStorage, err)
	}
	if err := f.Close(); err != nil {
		return "", 0, "", errors.Join(errUploadStorage, err)
	}
	return f.Name(), size, hex.EncodeToString(h.Sum(nil)), nil
}

// putUploadContent stores the content of a reserved upload. The body must be
// exactly the reserved size; a repeated transfer replaces earlier content
// until the upload is completed.
func (a *Auth) putUploadContent(ctx context.Context, p *principal, id string, src io.Reader) (Upload, error) {
	u, err := a.getUpload(ctx, a.db, p, id)
	if err != nil {
		return Upload{}, err
	}
	if u.State != uploadReserved && u.State != uploadUploaded {
		return Upload{}, errUploadState
	}
	if !a.lockUpload(id) {
		return Upload{}, errUploadInProgress
	}
	defer a.unlockUpload(id)
	tmp, size, sum, err := a.receiveFile(src, u.Size)
	if errors.Is(err, errUploadTooLarge) {
		return Upload{}, errSizeMismatch
	}
	if err != nil {
		return Upload{}, err
	}
	if size != u.Size {
		os.Remove(tmp)
		return Upload{}, errUploadIncomplete
	}
	final := a.attachmentPath(id)
	if err := os.Rename(tmp, final); err != nil {
		os.Remove(tmp)
		return Upload{}, errors.Join(errUploadStorage, err)
	}
	// The row may have expired or been pruned during the transfer.
	res, err := a.db.ExecContext(ctx, `UPDATE uploads SET state = 'uploaded', sha256 = ?
		WHERE id = ? AND state IN ('reserved', 'uploaded') AND expires_at > ?`, sum, id, a.now().Unix())
	if err == nil {
		var n int64
		if n, err = res.RowsAffected(); err == nil && n != 1 {
			err = errUploadExpired
		}
	}
	if err != nil {
		os.Remove(final)
		return Upload{}, err
	}
	u.State, u.SHA256 = uploadUploaded, sum
	return u, nil
}

// completeUpload confirms the client's checksum of the transferred content.
// A mismatch deletes the content so the client can transfer it again.
// Completing a completed upload with the same checksum changes nothing.
func (a *Auth) completeUpload(ctx context.Context, p *principal, id, sum string) (Upload, error) {
	if !a.lockUpload(id) {
		return Upload{}, errUploadInProgress
	}
	defer a.unlockUpload(id)
	u, err := a.getUpload(ctx, a.db, p, id)
	if err != nil {
		return Upload{}, err
	}
	switch {
	case u.State == uploadComplete && u.SHA256 == sum:
		return u, nil
	case u.State != uploadUploaded:
		return Upload{}, errUploadState
	case u.SHA256 != sum:
		if _, err := a.db.ExecContext(ctx, `UPDATE uploads SET state = 'reserved', sha256 = NULL
			WHERE id = ? AND state = 'uploaded'`, id); err != nil {
			return Upload{}, err
		}
		os.Remove(a.attachmentPath(id))
		return Upload{}, errChecksumMismatch
	}
	if _, err := a.db.ExecContext(ctx, `UPDATE uploads SET state = 'complete' WHERE id = ? AND state = 'uploaded'`, id); err != nil {
		return Upload{}, err
	}
	u.State = uploadComplete
	return u, nil
}

// storeWebUpload records a file the web form already received in full as a
// complete upload, ready for createPush. The row is written before the file
// is moved into place, so the stray-file sweep never removes it.
func (a *Auth) storeWebUpload(ctx context.Context, userID, id, tmp, name, mediaType string, size int64, sum string) error {
	now := a.now()
	if _, err := a.db.ExecContext(ctx, `INSERT INTO uploads (id, user_id, uploader, file_name, media_type, size, sha256, state, created_at, expires_at)
		VALUES (?, ?, '', ?, ?, ?, ?, 'complete', ?, ?)`, id, userID, name, mediaType, size, sum,
		now.Unix(), now.Add(uploadReservationTTL).Unix()); err != nil {
		return err
	}
	if err := os.Rename(tmp, a.attachmentPath(id)); err != nil {
		a.discardUpload(ctx, id)
		return errors.Join(errUploadStorage, err)
	}
	return nil
}

// discardUpload deletes an upload that was never attached and its content.
func (a *Auth) discardUpload(ctx context.Context, id string) {
	if _, err := a.db.ExecContext(ctx, "DELETE FROM uploads WHERE id = ? AND state != 'attached'", id); err != nil {
		a.logger.Error("discard upload", "upload", id, "error", err)
	}
	os.Remove(a.attachmentPath(id))
}

// openAttachment opens the content of a file push visible to p.
func (a *Auth) openAttachment(ctx context.Context, p *principal, id string) (*os.File, Attachment, error) {
	cond, args := visibleTo(p)
	var f Attachment
	var sum sql.NullString
	var state string
	var expires int64
	err := a.db.QueryRowContext(ctx, `SELECT u.id, u.file_name, u.media_type, u.size, u.sha256, u.state, u.expires_at
		FROM uploads u JOIN pushes p ON p.attachment_id = u.id WHERE u.id = ? AND `+cond, append([]any{id}, args...)...).
		Scan(&f.ID, &f.Name, &f.MediaType, &f.Size, &sum, &state, &expires)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, Attachment{}, errNotFound
	}
	if err != nil {
		return nil, Attachment{}, err
	}
	f.SHA256, f.ExpiresAt = sum.String, time.Unix(expires, 0).UTC()
	if state != uploadAttached || !a.now().Before(f.ExpiresAt) {
		return nil, Attachment{}, errUploadExpired
	}
	file, err := os.Open(a.attachmentPath(id))
	if errors.Is(err, os.ErrNotExist) {
		return nil, Attachment{}, errAttachmentMissing
	}
	return file, f, err
}

// pruneUploads deletes unattached uploads past their reservation, expires
// attached files past retention, and removes files no live upload owns:
// content left by deleted accounts and interrupted temporary files. Other
// names in the directory are never touched.
func (a *Auth) pruneUploads(ctx context.Context) error {
	now := a.now()
	rows, err := a.db.QueryContext(ctx, `DELETE FROM uploads
		WHERE state IN ('reserved', 'uploaded', 'complete') AND expires_at <= ? RETURNING id`, now.Unix())
	if err != nil {
		return err
	}
	stale, err := scanStrings(rows)
	if err != nil {
		return err
	}
	for _, id := range stale {
		os.Remove(a.attachmentPath(id))
	}
	expired, users, err := a.expireAttachments(ctx, now)
	if err != nil {
		return err
	}
	for _, id := range expired {
		os.Remove(a.attachmentPath(id))
	}
	for _, user := range users {
		a.live.notify(user)
	}
	entries, err := os.ReadDir(a.attachDir)
	if err != nil {
		return err
	}
	for _, e := range entries {
		name := e.Name()
		if strings.HasPrefix(name, uploadTempPrefix) {
			if info, err := e.Info(); err == nil && now.Sub(info.ModTime()) > uploadTempMaxAge {
				os.Remove(filepath.Join(a.attachDir, name))
			}
			continue
		}
		if !validUploadID(name) || !e.Type().IsRegular() {
			continue
		}
		var live bool
		if err := a.db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM uploads WHERE id = ? AND state != 'expired')",
			name).Scan(&live); err != nil {
			return err
		}
		if !live {
			os.Remove(filepath.Join(a.attachDir, name))
		}
	}
	return nil
}

// expireAttachments marks attached files past retention expired and records
// an update for their pushes, so clients stop offering the download.
func (a *Auth) expireAttachments(ctx context.Context, now time.Time) (ids, users []string, err error) {
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, nil, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, `UPDATE uploads SET state = 'expired'
		WHERE state = 'attached' AND expires_at <= ? RETURNING id`, now.Unix())
	if err != nil {
		return nil, nil, err
	}
	if ids, err = scanStrings(rows); err != nil {
		return nil, nil, err
	}
	seen := map[string]bool{}
	for _, id := range ids {
		var pushID, userID string
		if err := tx.QueryRowContext(ctx, "SELECT id, user_id FROM pushes WHERE attachment_id = ?", id).
			Scan(&pushID, &userID); errors.Is(err, sql.ErrNoRows) {
			continue
		} else if err != nil {
			return nil, nil, err
		}
		if err := recordEvent(ctx, tx, userID, eventPushUpdated, pushID, now); err != nil {
			return nil, nil, err
		}
		if !seen[userID] {
			seen[userID] = true
			users = append(users, userID)
		}
	}
	return ids, users, tx.Commit()
}

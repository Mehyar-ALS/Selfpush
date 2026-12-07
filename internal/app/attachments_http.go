package app

import (
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const downloadCSP = "default-src 'none'; sandbox"

var sha256Hex = regexp.MustCompile(`^[0-9a-f]{64}$`)

func (a *Auth) registerAttachments(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/uploads", a.handleReserveUpload)
	mux.HandleFunc("GET /api/v1/uploads/{id}", a.handleGetUpload)
	mux.HandleFunc("PUT /api/v1/uploads/{id}/content", a.handlePutUploadContent)
	mux.HandleFunc("POST /api/v1/uploads/{id}/completion", a.handleCompleteUpload)
	mux.HandleFunc("GET /api/v1/attachments/{id}/content", a.handleDownloadAttachment)
}

type uploadJSON struct {
	ID         string    `json:"id"`
	FileName   string    `json:"file_name"`
	MediaType  string    `json:"media_type"`
	Size       int64     `json:"size"`
	State      string    `json:"state"`
	SHA256     string    `json:"sha256,omitempty"`
	ExpiresAt  time.Time `json:"expires_at"`
	ContentURL string    `json:"content_url"`
}

// fileJSON is the file of a file push. ExpiresAt is when its content is
// deleted; once Expired, content_url answers 410.
type fileJSON struct {
	ID         string    `json:"id"`
	Name       string    `json:"name"`
	MediaType  string    `json:"media_type"`
	Size       int64     `json:"size"`
	SHA256     string    `json:"sha256"`
	ExpiresAt  time.Time `json:"expires_at"`
	Expired    bool      `json:"expired"`
	ContentURL string    `json:"content_url"`
}

func toUploadJSON(u Upload) uploadJSON {
	return uploadJSON{ID: u.ID, FileName: u.Name, MediaType: u.MediaType, Size: u.Size, State: u.State,
		SHA256: u.SHA256, ExpiresAt: u.ExpiresAt, ContentURL: "/api/v1/uploads/" + u.ID + "/content"}
}

func toFileJSON(f *Attachment) *fileJSON {
	if f == nil {
		return nil
	}
	return &fileJSON{ID: f.ID, Name: f.Name, MediaType: f.MediaType, Size: f.Size, SHA256: f.SHA256,
		ExpiresAt: f.ExpiresAt, Expired: f.Expired, ContentURL: attachmentURL(f.ID)}
}

func attachmentURL(id string) string {
	return "/api/v1/attachments/" + id + "/content"
}

// sizeText formats a byte count for people, in binary units.
func sizeText(n int64) string {
	const unit = 1024
	if n < unit {
		return strconv.FormatInt(n, 10) + " bytes"
	}
	value, suffix := float64(n), ""
	for _, s := range []string{"KiB", "MiB", "GiB"} {
		value, suffix = value/unit, s
		if value < unit {
			break
		}
	}
	return strconv.FormatFloat(value, 'f', 1, 64) + " " + suffix
}

// rollingReader keeps the connection's read deadline a fixed idle time
// ahead, so a slow but moving transfer is not cut off by the server timeout.
// It moves the write deadline too: the response is written after the last
// read, and the server's write timeout runs from the start of the request.
type rollingReader struct {
	r  io.Reader
	rc *http.ResponseController
}

func (d rollingReader) Read(p []byte) (int, error) {
	deadline := time.Now().Add(uploadIdleTimeout)
	d.rc.SetReadDeadline(deadline)
	d.rc.SetWriteDeadline(deadline)
	return d.r.Read(p)
}

// rollingWriter does the same for the write deadline of a download.
type rollingWriter struct {
	http.ResponseWriter
	rc *http.ResponseController
}

func (d rollingWriter) Write(p []byte) (int, error) {
	d.rc.SetWriteDeadline(time.Now().Add(uploadIdleTimeout))
	return d.ResponseWriter.Write(p)
}

func (d rollingWriter) Unwrap() http.ResponseWriter { return d.ResponseWriter }

func acquire(slots chan struct{}) bool {
	select {
	case slots <- struct{}{}:
		return true
	default:
		return false
	}
}

func busy(w http.ResponseWriter) {
	w.Header().Set("Retry-After", "10")
	writeError(w, http.StatusServiceUnavailable, "SERVER_BUSY", "Too many file transfers are running; try again shortly")
}

// writeUploadError answers the errors shared by the upload endpoints.
func (a *Auth) writeUploadError(w http.ResponseWriter, op string, err error) {
	switch {
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Upload not found")
	case errors.Is(err, errUploadExpired):
		writeError(w, http.StatusGone, "UPLOAD_EXPIRED", "The upload expired; reserve it again")
	case errors.Is(err, errUploadInProgress):
		writeError(w, http.StatusConflict, "UPLOAD_IN_PROGRESS", "Another transfer of this upload is running")
	case errors.Is(err, errUploadState):
		writeError(w, http.StatusConflict, "UPLOAD_STATE", "The upload is not in a state that allows this")
	case errors.Is(err, errSizeMismatch):
		writeError(w, http.StatusBadRequest, "SIZE_MISMATCH", "Send exactly the number of bytes that was reserved")
	case errors.Is(err, errUploadIncomplete):
		writeError(w, http.StatusBadRequest, "UPLOAD_INCOMPLETE", "The transfer ended early; send the content again")
	case errors.Is(err, errChecksumMismatch):
		writeError(w, http.StatusUnprocessableEntity, "CHECKSUM_MISMATCH",
			"The content does not match the checksum and was deleted; send it again")
	case errors.Is(err, errUploadStorage):
		a.logger.Error(op, "error", err)
		writeError(w, http.StatusInsufficientStorage, "STORAGE_FAILED", "The server could not store the file")
	default:
		a.serverError(w, op, err)
	}
}

func (a *Auth) handleReserveUpload(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateSender(w, r)
	if p == nil {
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	var req struct {
		FileName  string `json:"file_name"`
		MediaType string `json:"media_type"`
		Size      *int64 `json:"size"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Size == nil || *req.Size < 0 {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Send a JSON object with file_name, media_type, and size")
		return
	}
	name, problem := sanitizeFileName(req.FileName)
	if problem != "" {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", problem)
		return
	}
	if *req.Size > a.uploadMaxBytes {
		writeError(w, http.StatusRequestEntityTooLarge, "FILE_TOO_LARGE",
			"Files can be at most "+sizeText(a.uploadMaxBytes))
		return
	}
	if a.rateLimitedSend(w, p.user.ID) {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED", "Too many requests; wait and try again")
		return
	}
	u, err := a.reserveUpload(r.Context(), p, name, normalizeMediaType(req.MediaType), *req.Size)
	if errors.Is(err, errTooManyUploads) {
		writeError(w, http.StatusTooManyRequests, "TOO_MANY_UPLOADS",
			"Finish or wait out your pending uploads before starting another")
		return
	}
	if err != nil {
		a.serverError(w, "reserve upload", err)
		return
	}
	w.Header().Set("Location", "/api/v1/uploads/"+u.ID)
	writeJSON(w, http.StatusCreated, toUploadJSON(u))
}

func (a *Auth) handleGetUpload(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateSender(w, r)
	if p == nil {
		return
	}
	u, err := a.getUpload(r.Context(), a.db, p, r.PathValue("id"))
	if err != nil {
		a.writeUploadError(w, "get upload", err)
		return
	}
	writeJSON(w, http.StatusOK, toUploadJSON(u))
}

func (a *Auth) handlePutUploadContent(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateSender(w, r)
	if p == nil {
		return
	}
	u, err := a.getUpload(r.Context(), a.db, p, r.PathValue("id"))
	if err != nil {
		a.writeUploadError(w, "upload content", err)
		return
	}
	if r.ContentLength >= 0 && r.ContentLength != u.Size {
		a.writeUploadError(w, "upload content", errSizeMismatch)
		return
	}
	if !acquire(a.uploadSlots) {
		busy(w)
		return
	}
	defer func() { <-a.uploadSlots }()
	rc := http.NewResponseController(w)
	u, err = a.putUploadContent(r.Context(), p, u.ID, rollingReader{r: r.Body, rc: rc})
	rc.SetReadDeadline(time.Time{})
	if err != nil {
		a.writeUploadError(w, "upload content", err)
		return
	}
	writeJSON(w, http.StatusOK, toUploadJSON(u))
}

func (a *Auth) handleCompleteUpload(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateSender(w, r)
	if p == nil {
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	var req struct {
		SHA256 string `json:"sha256"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || !sha256Hex.MatchString(strings.ToLower(req.SHA256)) {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Send a JSON object with the content's sha256 in hexadecimal")
		return
	}
	u, err := a.completeUpload(r.Context(), p, r.PathValue("id"), strings.ToLower(req.SHA256))
	if err != nil {
		a.writeUploadError(w, "complete upload", err)
		return
	}
	writeJSON(w, http.StatusOK, toUploadJSON(u))
}

// handleDownloadAttachment serves the file of a push visible to the caller.
// It is always an attachment of type application/octet-stream in a sandbox,
// so an uploaded file never runs as a page of this origin. Range requests
// let clients resume.
func (a *Auth) handleDownloadAttachment(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	if !acquire(a.downloadSlots) {
		busy(w)
		return
	}
	defer func() { <-a.downloadSlots }()
	file, f, err := a.openAttachment(r.Context(), p, r.PathValue("id"))
	switch {
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Attachment not found")
		return
	case errors.Is(err, errUploadExpired), errors.Is(err, errAttachmentMissing):
		writeError(w, http.StatusGone, "ATTACHMENT_EXPIRED", "This file is no longer stored on the server")
		return
	case err != nil:
		a.serverError(w, "open attachment", err)
		return
	}
	defer file.Close()
	h := w.Header()
	h.Set("Content-Type", "application/octet-stream")
	h.Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{"filename": f.Name}))
	h.Set("Content-Security-Policy", downloadCSP)
	h.Set("ETag", `"`+f.SHA256+`"`)
	rc := http.NewResponseController(w)
	http.ServeContent(rollingWriter{ResponseWriter: w, rc: rc}, r, "", time.Time{}, file)
}

// webUpload is a file received by the web form, kept in a temporary file
// until the push is created.
type webUpload struct {
	tmp, name, mediaType, sum string
	size                      int64
}

// readSendForm reads the web send form. A multipart form streams its file
// part to a temporary file; the text fields share maxNoteRequestBytes. The
// caller removes the temporary file.
func (a *Auth) readSendForm(w http.ResponseWriter, r *http.Request) (map[string]string, *webUpload, error) {
	ct, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if ct != "multipart/form-data" {
		r.Body = http.MaxBytesReader(w, r.Body, maxNoteRequestBytes)
		if err := r.ParseForm(); err != nil {
			return nil, nil, errNoteTooLong
		}
		fields := map[string]string{}
		for k := range r.PostForm {
			fields[k] = r.PostForm.Get(k)
		}
		return fields, nil, nil
	}
	r.Body = http.MaxBytesReader(w, r.Body, a.uploadMaxBytes+maxNoteRequestBytes+64<<10)
	mr, err := r.MultipartReader()
	if err != nil {
		return nil, nil, errNoteTooLong
	}
	rc := http.NewResponseController(w)
	defer rc.SetReadDeadline(time.Time{})
	fields := map[string]string{}
	var upload *webUpload
	fail := func(err error) (map[string]string, *webUpload, error) {
		if upload != nil {
			os.Remove(upload.tmp)
		}
		return nil, nil, err
	}
	textLeft := int64(maxNoteRequestBytes)
	for {
		rc.SetReadDeadline(time.Now().Add(uploadIdleTimeout))
		part, err := mr.NextPart()
		if err == io.EOF {
			return fields, upload, nil
		}
		if err != nil {
			if _, ok := errors.AsType[*http.MaxBytesError](err); ok {
				return fail(errUploadTooLarge)
			}
			return fail(errUploadIncomplete)
		}
		if part.FormName() == "file" && part.FileName() != "" {
			if upload != nil {
				part.Close()
				return fail(errTooManyFiles)
			}
			name, problem := sanitizeFileName(part.FileName())
			if problem != "" {
				name = "file"
			}
			if !acquire(a.uploadSlots) {
				part.Close()
				return fail(errServerBusy)
			}
			tmp, size, sum, err := a.receiveFile(rollingReader{r: part, rc: rc}, a.uploadMaxBytes)
			<-a.uploadSlots
			part.Close()
			if err != nil {
				return fail(err)
			}
			upload = &webUpload{tmp: tmp, name: name, mediaType: normalizeMediaType(part.Header.Get("Content-Type")),
				sum: sum, size: size}
			continue
		}
		b, err := io.ReadAll(io.LimitReader(part, textLeft+1))
		part.Close()
		if err != nil {
			return fail(errUploadIncomplete)
		}
		if textLeft -= int64(len(b)); textLeft < 0 {
			return fail(errNoteTooLong)
		}
		if name := part.FormName(); name != "" && name != "file" {
			if _, seen := fields[name]; !seen {
				fields[name] = string(b)
			}
		}
	}
}

var (
	errNoteTooLong  = errors.New("form text is too long")
	errTooManyFiles = errors.New("more than one file")
	errServerBusy   = errors.New("too many transfers")
)

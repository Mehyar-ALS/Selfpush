package app

import (
	"context"
	"errors"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"time"
)

// pushSelection names the pushes to delete: the one with ID, or, when ID is
// empty, every push created at or before Until.
type pushSelection struct {
	ID    string
	Until time.Time
}

// deletePushes deletes the selected pushes that p can see, for every device.
// Each one stays as an empty row, with its file gone and its queued hints
// cancelled, and gets a push.deleted event so other devices drop it; the row
// itself goes once that event is pruned. Deleting a push that is already
// deleted succeeds and counts nothing. A single ID that p cannot see, or that
// does not exist, is errNotFound.
func (a *Auth) deletePushes(ctx context.Context, p *principal, sel pushSelection) (int, error) {
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	cond, args := visibleTo(p)
	if sel.ID != "" {
		cond, args = cond+" AND p.id = ?", append(args, sel.ID)
	} else {
		cond, args = cond+" AND p.created_at <= ?", append(args, sel.Until.Unix())
	}
	rows, err := tx.QueryContext(ctx, `SELECT p.id, coalesce(p.attachment_id, ''), p.deleted_at IS NOT NULL
		FROM pushes p WHERE `+cond, args...)
	if err != nil {
		return 0, err
	}
	var ids, uploads []string
	found := false
	for rows.Next() {
		var id, upload string
		var deleted bool
		if err := rows.Scan(&id, &upload, &deleted); err != nil {
			rows.Close()
			return 0, err
		}
		found = true
		if deleted {
			continue
		}
		ids = append(ids, id)
		if upload != "" {
			uploads = append(uploads, upload)
		}
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return 0, err
	}
	if sel.ID != "" && !found {
		return 0, errNotFound
	}
	for _, id := range ids {
		for _, stmt := range []struct {
			query string
			args  []any
		}{
			{`UPDATE pushes SET deleted_at = ?, type = 'note', title = '', body = '', url = NULL, attachment_id = NULL
				WHERE id = ?`, []any{now.Unix(), id}},
			{`UPDATE push_recipients SET state = ?, next_attempt_at = NULL
				WHERE push_id = ? AND state = 'pending'`, []any{deliveryCancelled, id}},
			// A send retried after this must not answer with the deleted push.
			{"DELETE FROM idempotency_keys WHERE push_id = ?", []any{id}},
		} {
			if _, err := tx.ExecContext(ctx, stmt.query, stmt.args...); err != nil {
				return 0, err
			}
		}
		if err := recordEvent(ctx, tx, p.user.ID, eventPushDeleted, id, now); err != nil {
			return 0, err
		}
	}
	for _, id := range uploads {
		if _, err := tx.ExecContext(ctx, "DELETE FROM uploads WHERE id = ?", id); err != nil {
			return 0, err
		}
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	for _, id := range uploads {
		os.Remove(a.attachmentPath(id))
	}
	if len(ids) > 0 {
		a.live.notify(p.user.ID)
	}
	return len(ids), nil
}

// handleDeletePush deletes one push for every device.
func (a *Auth) handleDeletePush(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	switch _, err := a.deletePushes(r.Context(), p, pushSelection{ID: r.PathValue("id")}); {
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Push not found")
	case err != nil:
		a.serverError(w, "delete push", err)
	default:
		w.WriteHeader(http.StatusNoContent)
	}
}

// handleDeletePushes deletes, for every device, the caller's pushes created
// at or before the until time, which the caller takes from the newest push it
// shows, so a push that arrives meanwhile is kept.
func (a *Auth) handleDeletePushes(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	until, err := time.Parse(time.RFC3339, r.URL.Query().Get("until"))
	if err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "until must be an RFC 3339 time, such as the newest push's created_at")
		return
	}
	n, err := a.deletePushes(r.Context(), p, pushSelection{Until: until})
	if err != nil {
		a.serverError(w, "delete pushes", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": n})
}

// handleDeletePushPage deletes one push from the Pushes page.
func (a *Auth) handleDeletePushPage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	_, err := a.deletePushes(r.Context(), &principal{user: user}, pushSelection{ID: r.PathValue("id")})
	if err != nil && !errors.Is(err, errNotFound) {
		a.serverError(w, "delete push", err)
		return
	}
	a.logger.Info("push deleted", "user", user.Username)
	http.Redirect(w, r, inboxReturn(r), http.StatusSeeOther)
}

// handleClearPushesPage deletes every push the page showed: those created at
// or before the time the page was made.
func (a *Auth) handleClearPushesPage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	secs, err := strconv.ParseInt(r.PostFormValue("until"), 10, 64)
	if err != nil || secs <= 0 {
		http.Redirect(w, r, "/inbox", http.StatusSeeOther)
		return
	}
	n, err := a.deletePushes(r.Context(), &principal{user: user}, pushSelection{Until: time.Unix(secs, 0)})
	if err != nil {
		a.serverError(w, "clear pushes", err)
		return
	}
	a.logger.Info("pushes cleared", "user", user.Username, "count", n)
	http.Redirect(w, r, "/inbox", http.StatusSeeOther)
}

// inboxReturn keeps the filter and search the person was using, and nothing else.
func inboxReturn(r *http.Request) string {
	q := url.Values{}
	for _, key := range []string{"show", "q"} {
		if v := r.PostFormValue(key); v != "" {
			q.Set(key, v)
		}
	}
	if len(q) == 0 {
		return "/inbox"
	}
	return "/inbox?" + q.Encode()
}

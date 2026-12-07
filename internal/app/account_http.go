package app

import (
	"crypto/sha256"
	"errors"
	"html/template"
	"net/http"
)

var accountTemplate = template.Must(template.ParseFS(assets, "web/account.html", "web/layout.html"))

type accountPage struct {
	Nav navView
	// LocalMode is true when accounts sign in with a password here.
	LocalMode bool
	// HasPassword is false for an account that has only ever used Authelia.
	HasPassword bool
	// Changed is set after a successful password change.
	Changed bool
	Error   string
}

func (a *Auth) registerAccount(mux *http.ServeMux) {
	mux.HandleFunc("GET /account", a.handleAccountPage)
	if a.mode == LoginLocal {
		mux.HandleFunc("POST /account/password", a.handleChangePassword)
	}
}

func (a *Auth) handleAccountPage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	page := accountPage{}
	if r.URL.Query().Get("changed") == "1" {
		page.Changed = true
	}
	a.renderAccount(w, r, http.StatusOK, user, page)
}

func (a *Auth) renderAccount(w http.ResponseWriter, r *http.Request, status int, user *User, page accountPage) {
	var encoded string
	if err := a.db.QueryRowContext(r.Context(), "SELECT password_hash FROM users WHERE id = ?", user.ID).Scan(&encoded); err != nil {
		a.serverError(w, "load account", err)
		return
	}
	page.Nav, page.LocalMode, page.HasPassword = a.nav(r, user, tabAccount), a.mode == LoginLocal, encoded != ""
	a.render(w, status, accountTemplate, page)
}

// handleChangePassword lets a signed-in account replace its own password. It
// needs the current one, so a session left open on a shared computer is not
// enough to lock the owner out. Other browser sessions end; devices and
// automation tokens keep working.
func (a *Auth) handleChangePassword(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	fail := func(status int, message string) {
		a.renderAccount(w, r, status, user, accountPage{Error: message})
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	if err := r.ParseForm(); err != nil {
		fail(http.StatusBadRequest, "The form could not be read.")
		return
	}
	ip, now := clientIP(r), a.now()
	if !a.ipLimit.allow(ip, now) || !a.userLimit.allow(user.Username, now) {
		a.logger.Warn("password change rate limited", "user", user.Username, "remote", ip)
		w.Header().Set("Retry-After", "60")
		fail(http.StatusTooManyRequests, "Too many attempts. Wait a minute and try again.")
		return
	}
	current, next := r.PostForm.Get("current"), r.PostForm.Get("password")
	checked, err := a.authenticate(r.Context(), user.Username, current)
	if err != nil {
		a.serverError(w, "check password", err)
		return
	}
	if checked == nil || checked.ID != user.ID {
		a.logger.Info("password change refused: wrong current password", "user", user.Username, "remote", ip)
		fail(http.StatusBadRequest, "The current password is not right.")
		return
	}
	if problem := passwordProblem(user.Username, next, r.PostForm.Get("confirm")); problem != "" {
		fail(http.StatusBadRequest, problem)
		return
	}
	if next == current {
		fail(http.StatusBadRequest, "The new password is the same as the current one.")
		return
	}
	a.userLimit.reset(user.Username)
	encoded, err := a.hash(r.Context(), next)
	if err != nil {
		a.serverError(w, "hash password", err)
		return
	}
	signedOut, err := a.changePassword(r, user, encoded, ip)
	if errors.Is(err, errNotFound) {
		// The session ended, or the account was disabled, while the hash was made.
		http.Redirect(w, r, "/login", http.StatusSeeOther)
		return
	}
	if err != nil {
		a.serverError(w, "change password", err)
		return
	}
	a.logger.Info("password changed", "user", user.Username, "other_sessions_ended", signedOut, "remote", ip)
	http.Redirect(w, r, "/account?changed=1", http.StatusSeeOther)
}

// changePassword stores the new hash and ends every session of the account
// but the one making the change. It returns how many sessions ended.
func (a *Auth) changePassword(r *http.Request, user *User, encoded, ip string) (int, error) {
	ctx := r.Context()
	c, err := r.Cookie(a.cookieName)
	if err != nil {
		return 0, errNotFound
	}
	keep := sha256.Sum256([]byte(c.Value))
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	res, err := tx.ExecContext(ctx, "UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ? AND disabled_at IS NULL",
		encoded, a.now().Unix(), user.ID)
	if err != nil {
		return 0, err
	}
	if n, err := res.RowsAffected(); err != nil || n != 1 {
		return 0, errors.Join(errNotFound, err)
	}
	var mine int
	if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM sessions WHERE token_hash = ? AND user_id = ?", keep[:], user.ID).Scan(&mine); err != nil {
		return 0, err
	}
	if mine != 1 {
		return 0, errNotFound
	}
	res, err = tx.ExecContext(ctx, "DELETE FROM sessions WHERE user_id = ? AND token_hash != ?", user.ID, keep[:])
	if err != nil {
		return 0, err
	}
	ended, err := res.RowsAffected()
	if err != nil {
		return 0, err
	}
	who := actor{id: user.ID, name: user.Username, remote: ip}
	if err := a.audit(ctx, tx, who, "account.password.change", user.ID, user.Username, ""); err != nil {
		return 0, err
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return int(ended), nil
}

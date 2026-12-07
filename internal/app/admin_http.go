package app

import (
	"database/sql"
	"errors"
	"html/template"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"
)

var (
	adminTemplate        = template.Must(template.ParseFS(assets, "web/admin.html", "web/layout.html"))
	adminAccountTemplate = template.Must(template.ParseFS(assets, "web/admin-account.html", "web/layout.html"))
	linkTemplate         = template.Must(template.ParseFS(assets, "web/link.html"))
	accountSetupTemplate = template.Must(template.ParseFS(assets, "web/account-setup.html"))
)

// codePageCSP allows code.js, which moves an invite code from the URL
// fragment into the form.
const codePageCSP = "default-src 'none'; style-src 'self'; img-src 'self'; script-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"

// settingView is one Compose setting in words: what it does, its value, and
// the variable that sets it.
type settingView struct {
	Label, Value, Source string
}

type settingGroup struct {
	Title    string
	Settings []settingView
}

// configSettings lists the Compose-owned settings for administrators, in
// plain words. They are read-only in the web interface, and secrets are never
// shown.
func configSettings(cfg Config) []settingGroup {
	days := func(d time.Duration) string {
		n := int(d / (24 * time.Hour))
		if n == 1 {
			return "1 day"
		}
		return strconv.Itoa(n) + " days"
	}
	groups := func(g []string) string {
		if len(g) == 0 {
			return "None"
		}
		return strings.Join(g, ", ")
	}

	signIn := []settingView{{"How people sign in", loginModeLabel(cfg), "APP_LOGIN_MODE"}}
	if cfg.LoginMode == LoginLocal {
		reset := "Off"
		if cfg.PasswordResetUser != "" {
			reset = "On for " + cfg.PasswordResetUser + ": each start logs a new setup code and signs them out. Remove it once the password is set."
		}
		signIn = append(signIn, settingView{"Password reset", reset, "APP_PASSWORD_RESET_USER"})
	}
	if o := cfg.OIDC; o != nil {
		signIn = append(signIn,
			settingView{"Authelia server", o.Issuer, "APP_OIDC_ISSUER"},
			settingView{"Authelia client", o.ClientID + ", secret set (not shown)", "APP_OIDC_CLIENT_ID"},
			settingView{"Groups allowed to sign in", groups(o.AllowedGroups), "APP_OIDC_ALLOWED_GROUPS"},
			settingView{"Administrator groups", groups(o.AdminGroups), "APP_OIDC_ADMIN_GROUPS"},
		)
	} else if cfg.LoginMode != LoginDisabled {
		signIn = append(signIn, settingView{"Authelia", "Not set up", "APP_OIDC_ISSUER"})
	}

	privateNetworks := "Not allowed"
	if cfg.PushAllowPrivateNetworks {
		privateNetworks = "Allowed, including plain HTTP"
	}
	return []settingGroup{
		{"Sign-in", signIn},
		{"Files and messages", []settingView{
			{"Largest file", strconv.FormatInt(cfg.UploadMaxBytes>>20, 10) + " MB", "APP_UPLOAD_MAX_MB"},
			{"Files stay downloadable for", days(cfg.UploadRetention), "APP_UPLOAD_RETENTION_DAYS"},
			{"Encrypted items wait for their device for", "Up to " + days(cfg.EnvelopeRetention), "APP_ENVELOPE_RETENTION_DAYS"},
			{"Push servers on private networks", privateNetworks, "APP_PUSH_ALLOW_PRIVATE_NETWORKS"},
		}},
		{"Server", []settingView{
			{"Public address", cfg.PublicURL, "APP_PUBLIC_URL"},
			{"Listens on", listenLabel(cfg.ListenAddr), "APP_LISTEN_ADDR"},
			{"Data folder", cfg.DataDir, "APP_DATA_DIR"},
		}},
	}
}

func loginModeLabel(cfg Config) string {
	switch cfg.LoginMode {
	case LoginOIDC:
		return "Authelia only"
	case LoginDisabled:
		return "Off: nobody can sign in"
	}
	if cfg.OIDC != nil {
		return "Username and password; accounts can be linked to Authelia"
	}
	return "Username and password"
}

// listenLabel words an address such as ":8080" or "127.0.0.1:8080".
func listenLabel(addr string) string {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return addr
	}
	if host == "" {
		return "Port " + port + " on every network interface"
	}
	return "Port " + port + " on " + host
}

type accountView struct {
	ID, Username, Created, Disabled string
	IsAdmin, HasPassword, Self      bool
	Identities, Devices, Sessions   int
	Pushes                          int
}

type auditView struct {
	At, Actor, Action, Target, Detail, Remote string
}

type newInviteView struct {
	Kind, Username, Code, URL, Expires string
}

type adminPage struct {
	Nav navView
	// Version is the server build, shown with the server checks.
	Version   string
	Error     string
	LocalMode bool
	Username  string
	New       *newInviteView
	Accounts  []accountView
	Settings  []settingGroup
	Audit     []auditView
}

type identityView struct {
	Issuer, Subject, Linked, LastLogin string
}

type inviteView struct {
	ID, Kind, Created, Expires string
}

type adminAccountPage struct {
	Nav        navView
	Error      string
	Account    accountView
	Identities []identityView
	Devices    []deviceView
	Invites    []inviteView
	New        *newInviteView
	Audit      []auditView
	// Offered actions; the server checks each one again when it is posted.
	CanPasswordInvite, CanLinkInvite, CanDelete, CanUnlink bool
	OIDCMode                                               bool
}

type linkPage struct {
	Name, Code, Username, Error string
	Confirm, Done, OIDCMode     bool
}

type accountSetupPage struct {
	Name, Error string
}

func (a *Auth) registerAdmin(mux *http.ServeMux) {
	mux.HandleFunc("GET /admin", a.handleAdminPage)
	mux.HandleFunc("GET /admin/accounts/{id}", a.handleAdminAccountPage)
	mux.HandleFunc("POST /admin/accounts/{id}/invites/{invite}/cancel", a.handleAdminCancelInvite)
	mux.HandleFunc("POST /admin/accounts/{id}/disable", a.adminAction("disable"))
	mux.HandleFunc("POST /admin/accounts/{id}/enable", a.adminAction("enable"))
	mux.HandleFunc("POST /admin/accounts/{id}/sessions/revoke", a.adminAction("sessions"))
	mux.HandleFunc("POST /admin/accounts/{id}/devices/revoke", a.adminAction("devices"))
	mux.HandleFunc("POST /admin/accounts/{id}/devices/{device}/revoke", a.adminAction("device"))
	mux.HandleFunc("POST /admin/accounts/{id}/unlink", a.adminAction("unlink"))
	mux.HandleFunc("POST /admin/accounts/{id}/delete", a.adminAction("delete"))
	mux.HandleFunc("GET /code.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		http.ServeFileFS(w, r, assets, "web/code.js")
	})
	if a.mode == LoginLocal {
		mux.HandleFunc("POST /admin/accounts", a.handleAdminCreateAccount)
		mux.HandleFunc("POST /admin/accounts/{id}/password-invite", a.handleAdminInvite(inviteKindPassword))
		mux.HandleFunc("GET /account/setup", a.handleAccountSetupPage)
		mux.HandleFunc("POST /account/setup", a.handleAccountSetup)
	}
	if a.oidc != nil {
		mux.HandleFunc("POST /admin/accounts/{id}/link-invite", a.handleAdminInvite(inviteKindLink))
		mux.HandleFunc("GET /link", a.handleLinkPage)
		mux.HandleFunc("POST /link", a.handleLink)
	}
}

// adminUser returns the signed-in administrator. Everyone else gets the same
// 404 as an unknown path, so the pages do not reveal themselves.
func (a *Auth) adminUser(w http.ResponseWriter, r *http.Request) *User {
	user := a.webUser(w, r)
	if user != nil && !user.IsAdmin {
		notFound(w)
		return nil
	}
	return user
}

func adminActor(r *http.Request, user *User) actor {
	return actor{id: user.ID, name: user.Username, remote: clientIP(r)}
}

// adminProblem maps a refused change to a status and a message.
func adminProblem(err error) (int, string) {
	switch {
	case errors.Is(err, errSelfAction):
		return http.StatusConflict, "You cannot do this to your own account."
	case errors.Is(err, errNotFound):
		return http.StatusNotFound, "That account or item no longer exists."
	case errors.Is(err, errUsernameTaken):
		return http.StatusConflict, "That username is already taken."
	case errors.Is(err, errAccountNotEmpty):
		return http.StatusConflict, "Only accounts that never had pushes or devices can be deleted. Disable this account instead."
	case errors.Is(err, errAccountClaimed):
		return http.StatusConflict, "This account is already set up or in use, so a setup code would let you take it over. " +
			"For a forgotten password, the operator sets APP_PASSWORD_RESET_USER."
	case errors.Is(err, errAlreadyLinked):
		return http.StatusConflict, "This account is already linked to an Authelia identity. Unlink it first."
	case errors.Is(err, errAccountDisabled):
		return http.StatusConflict, "Enable the account first."
	}
	return 0, ""
}

func toAccountView(acct Account, self *User) accountView {
	v := accountView{ID: acct.ID, Username: acct.Username, Created: acct.CreatedAt.Format(displayTime),
		IsAdmin: acct.IsAdmin, HasPassword: acct.HasPassword, Self: self != nil && self.ID == acct.ID,
		Identities: acct.Identities, Devices: acct.ActiveDevices, Sessions: acct.Sessions, Pushes: acct.Pushes}
	if !acct.DisabledAt.IsZero() {
		v.Disabled = acct.DisabledAt.Format(displayTime)
	}
	return v
}

func toAuditViews(entries []AuditEntry) []auditView {
	out := make([]auditView, len(entries))
	for i, e := range entries {
		out[i] = auditView{At: e.At.Format(displayTime), Actor: e.Actor, Action: e.Action,
			Target: e.Target, Detail: e.Detail, Remote: e.Remote}
	}
	return out
}

func (a *Auth) newInvite(kind, username, code string, inv Invite) *newInviteView {
	path := "/account/setup#"
	if kind == inviteKindLink {
		path = "/link#"
	}
	return &newInviteView{Kind: kind, Username: username, Code: code,
		URL: a.publicURL + path + code, Expires: inv.ExpiresAt.Format(displayTime)}
}

func (a *Auth) renderAdmin(w http.ResponseWriter, r *http.Request, status int, user *User, page adminPage) {
	accounts, err := a.listAccounts(r.Context())
	if err != nil {
		a.serverError(w, "list accounts", err)
		return
	}
	entries, err := a.auditEntries(r.Context(), "", auditPageSize)
	if err != nil {
		a.serverError(w, "list audit log", err)
		return
	}
	page.Nav, page.LocalMode, page.Settings = a.nav(r, user, tabAdmin), a.mode == LoginLocal, a.settings
	page.Version = a.version
	for _, acct := range accounts {
		page.Accounts = append(page.Accounts, toAccountView(acct, user))
	}
	page.Audit = toAuditViews(entries)
	a.render(w, status, adminTemplate, page)
}

func (a *Auth) handleAdminPage(w http.ResponseWriter, r *http.Request) {
	if user := a.adminUser(w, r); user != nil {
		a.renderAdmin(w, r, http.StatusOK, user, adminPage{})
	}
}

// handleAdminCreateAccount shows the new account's setup code in the POST
// response only, like enrollment keys.
func (a *Auth) handleAdminCreateAccount(w http.ResponseWriter, r *http.Request) {
	user := a.adminUser(w, r)
	if user == nil {
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	if err := r.ParseForm(); err != nil {
		a.renderAdmin(w, r, http.StatusBadRequest, user, adminPage{Error: "The form could not be read."})
		return
	}
	username := normalizeUsername(r.PostForm.Get("username"))
	if !validUsername(username) {
		a.renderAdmin(w, r, http.StatusBadRequest, user, adminPage{Username: truncate(username, maxUsernameLen),
			Error: "Use 1-64 lowercase letters, digits, dots, hyphens, or underscores, starting with a letter or digit."})
		return
	}
	acct, inv, code, err := a.createLocalAccount(r.Context(), adminActor(r, user), username)
	if status, msg := adminProblem(err); status != 0 {
		a.renderAdmin(w, r, status, user, adminPage{Username: username, Error: msg})
		return
	}
	if err != nil {
		a.serverError(w, "create account", err)
		return
	}
	a.renderAdmin(w, r, http.StatusCreated, user, adminPage{New: a.newInvite(inviteKindPassword, acct.Username, code, inv)})
}

func (a *Auth) renderAdminAccount(w http.ResponseWriter, r *http.Request, status int, user *User, id string, page adminAccountPage) {
	ctx := r.Context()
	acct, err := a.getAccount(ctx, a.db, id)
	if errors.Is(err, errNotFound) {
		a.renderAdmin(w, r, http.StatusNotFound, user, adminPage{Error: "That account no longer exists."})
		return
	}
	if err != nil {
		a.serverError(w, "load account", err)
		return
	}
	identities, err := a.accountIdentities(ctx, id)
	if err != nil {
		a.serverError(w, "load identities", err)
		return
	}
	devices, err := a.listDevices(ctx, id)
	if err != nil {
		a.serverError(w, "list devices", err)
		return
	}
	invites, err := a.pendingInvites(ctx, id)
	if err != nil {
		a.serverError(w, "list invites", err)
		return
	}
	entries, err := a.auditEntries(ctx, id, 20)
	if err != nil {
		a.serverError(w, "list audit log", err)
		return
	}
	var everHadDevices bool
	if err := a.db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM devices WHERE user_id = ?)", id).Scan(&everHadDevices); err != nil {
		a.serverError(w, "count devices", err)
		return
	}
	page.Nav, page.Account, page.OIDCMode = a.nav(r, user, tabAdmin), toAccountView(acct, user), a.mode == LoginOIDC
	for _, i := range identities {
		v := identityView{Issuer: i.Issuer, Subject: i.Subject, Linked: i.CreatedAt.Format(displayTime), LastLogin: "never"}
		if !i.LastLoginAt.IsZero() {
			v.LastLogin = i.LastLoginAt.Format(displayTime)
		}
		page.Identities = append(page.Identities, v)
	}
	for _, d := range devices {
		page.Devices = append(page.Devices, deviceView{ID: d.ID, Name: d.Name, Added: d.CreatedAt.UTC().Format(displayTime),
			LastSeen: d.LastSeenAt.UTC().Format(displayTime), PushRegistered: d.PushRegistered})
	}
	for _, inv := range invites {
		page.Invites = append(page.Invites, inviteView{ID: inv.ID, Kind: inv.Kind,
			Created: inv.CreatedAt.Format(displayTime), Expires: inv.ExpiresAt.Format(displayTime)})
	}
	page.Audit = toAuditViews(entries)
	self, enabled := acct.ID == user.ID, acct.DisabledAt.IsZero()
	page.CanPasswordInvite = a.mode == LoginLocal && !self && enabled && !acct.IsAdmin && !acct.HasPassword &&
		acct.Identities == 0 && acct.Pushes == 0 && acct.ActiveDevices == 0
	page.CanLinkInvite = a.oidc != nil && enabled && acct.Identities == 0
	page.CanUnlink = acct.Identities > 0 && !(self && a.mode == LoginOIDC)
	page.CanDelete = !self && acct.Pushes == 0 && !everHadDevices
	a.render(w, status, adminAccountTemplate, page)
}

func (a *Auth) handleAdminAccountPage(w http.ResponseWriter, r *http.Request) {
	if user := a.adminUser(w, r); user != nil {
		a.renderAdminAccount(w, r, http.StatusOK, user, r.PathValue("id"), adminAccountPage{})
	}
}

func (a *Auth) handleAdminInvite(kind string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		user := a.adminUser(w, r)
		if user == nil {
			return
		}
		id := r.PathValue("id")
		issue := a.issuePasswordInvite
		if kind == inviteKindLink {
			issue = a.issueLinkInvite
		}
		acct, inv, code, err := issue(r.Context(), adminActor(r, user), id)
		if status, msg := adminProblem(err); status != 0 {
			a.renderAdminAccount(w, r, status, user, id, adminAccountPage{Error: msg})
			return
		}
		if err != nil {
			a.serverError(w, "create invite", err)
			return
		}
		a.renderAdminAccount(w, r, http.StatusCreated, user, id, adminAccountPage{New: a.newInvite(kind, acct.Username, code, inv)})
	}
}

func (a *Auth) handleAdminCancelInvite(w http.ResponseWriter, r *http.Request) {
	user := a.adminUser(w, r)
	if user == nil {
		return
	}
	id := r.PathValue("id")
	err := a.cancelInvite(r.Context(), adminActor(r, user), id, r.PathValue("invite"))
	a.finishAdminAction(w, r, user, id, err, "cancel invite")
}

// adminAction handles the account changes that need no form fields.
func (a *Auth) adminAction(action string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		user := a.adminUser(w, r)
		if user == nil {
			return
		}
		ctx, who, id := r.Context(), adminActor(r, user), r.PathValue("id")
		var err error
		switch action {
		case "disable", "enable":
			err = a.setDisabled(ctx, who, id, action == "disable")
		case "sessions":
			err = a.revokeSessions(ctx, who, id)
		case "devices":
			err = a.adminRevokeDevices(ctx, who, id, "")
		case "device":
			err = a.adminRevokeDevices(ctx, who, id, r.PathValue("device"))
		case "unlink":
			err = a.unlinkIdentities(ctx, who, id)
		case "delete":
			if err = a.deleteAccount(ctx, who, id); err == nil {
				http.Redirect(w, r, "/admin", http.StatusSeeOther)
				return
			}
		}
		a.finishAdminAction(w, r, user, id, err, action)
	}
}

func (a *Auth) finishAdminAction(w http.ResponseWriter, r *http.Request, user *User, id string, err error, action string) {
	if status, msg := adminProblem(err); status != 0 {
		a.renderAdminAccount(w, r, status, user, id, adminAccountPage{Error: msg})
		return
	}
	if err != nil {
		a.serverError(w, "admin "+action, err)
		return
	}
	http.Redirect(w, r, "/admin/accounts/"+id, http.StatusSeeOther)
}

func (a *Auth) renderLink(w http.ResponseWriter, status int, page linkPage) {
	page.Name, page.OIDCMode = DisplayName, a.mode == LoginOIDC
	w.Header().Set("Content-Security-Policy", codePageCSP)
	a.render(w, status, linkTemplate, page)
}

func (a *Auth) handleLinkPage(w http.ResponseWriter, r *http.Request) {
	a.renderLink(w, http.StatusOK, linkPage{})
}

// handleLink checks a link invite, asks the person to confirm the account it
// names, and then starts the provider sign-in that proves their identity.
func (a *Auth) handleLink(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	if err := r.ParseForm(); err != nil {
		a.renderLink(w, http.StatusBadRequest, linkPage{Error: "The form could not be read."})
		return
	}
	code := r.PostForm.Get("code")
	if !a.ipLimit.allow(clientIP(r), a.now()) {
		w.Header().Set("Retry-After", "60")
		a.renderLink(w, http.StatusTooManyRequests, linkPage{Error: "Too many attempts. Wait a minute and try again."})
		return
	}
	inv, _, username, err := a.findInvite(r.Context(), a.db, inviteKindLink, code)
	if errors.Is(err, errInviteInvalid) {
		a.logger.Info("link invite rejected", "remote", clientIP(r))
		a.renderLink(w, http.StatusBadRequest, linkPage{
			Error: "This invitation code is not valid. It may have expired, been cancelled, or been used. Ask your administrator for a new one."})
		return
	}
	if err != nil {
		a.serverError(w, "find invite", err)
		return
	}
	if r.PostForm.Get("confirm") != "yes" {
		a.renderLink(w, http.StatusOK, linkPage{Code: normalizeCode(code), Username: username, Confirm: true})
		return
	}
	a.beginOIDC(w, r, oidcTxn{linkInvite: inv.ID})
}

// finishLinkInvite completes a link invite after the provider verified the
// identity. It changes no session: the person signs in separately.
func (a *Auth) finishLinkInvite(w http.ResponseWriter, r *http.Request, inviteID string, id *oidcIdentity) {
	ip := clientIP(r)
	username, err := a.linkInvitedIdentity(r.Context(), inviteID, a.oidc.cfg.Issuer, id.subject, ip)
	switch {
	case errors.Is(err, errInviteInvalid):
		a.logger.Warn("link invite rejected at callback", "remote", ip)
		a.oidcFail(w, http.StatusBadRequest, "/", "This invitation expired, was cancelled, or was already used. Ask your administrator for a new one.")
	case errors.Is(err, errIdentityTaken):
		a.logger.Warn("link invite rejected", "reason", "identity linked to another account", "remote", ip)
		a.oidcFail(w, http.StatusConflict, "/", "Your Authelia account is already linked to the Selfpush account "+
			strconv.Quote(username)+". Ask your administrator to resolve this; accounts are never merged.")
	case errors.Is(err, errAlreadyLinked):
		a.oidcFail(w, http.StatusConflict, "/", "That Selfpush account is already linked to a different Authelia account.")
	case err != nil:
		a.serverError(w, "link invited identity", err)
	default:
		a.renderLink(w, http.StatusOK, linkPage{Done: true, Username: username})
	}
}

func (a *Auth) renderAccountSetup(w http.ResponseWriter, status int, page accountSetupPage) {
	page.Name = DisplayName
	w.Header().Set("Content-Security-Policy", codePageCSP)
	a.render(w, status, accountSetupTemplate, page)
}

func (a *Auth) handleAccountSetupPage(w http.ResponseWriter, r *http.Request) {
	a.renderAccountSetup(w, http.StatusOK, accountSetupPage{})
}

// handleAccountSetup redeems a password invite: the person chooses the first
// password of the account an administrator created and is signed in.
func (a *Auth) handleAccountSetup(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	if err := r.ParseForm(); err != nil {
		a.renderAccountSetup(w, http.StatusBadRequest, accountSetupPage{Error: "The form could not be read."})
		return
	}
	ip := clientIP(r)
	if !a.ipLimit.allow(ip, a.now()) {
		w.Header().Set("Retry-After", "60")
		a.renderAccountSetup(w, http.StatusTooManyRequests, accountSetupPage{Error: "Too many attempts. Wait a minute and try again."})
		return
	}
	const invalid = "This setup code is not valid. It may have expired, been cancelled, or been used. Ask your administrator for a new one."
	inv, userID, username, err := a.findInvite(r.Context(), a.db, inviteKindPassword, r.PostForm.Get("code"))
	if errors.Is(err, errInviteInvalid) {
		a.logger.Info("account setup code rejected", "remote", ip)
		a.renderAccountSetup(w, http.StatusBadRequest, accountSetupPage{Error: invalid})
		return
	}
	if err != nil {
		a.serverError(w, "find invite", err)
		return
	}
	if problem := passwordProblem(username, r.PostForm.Get("password"), r.PostForm.Get("confirm")); problem != "" {
		a.renderAccountSetup(w, http.StatusBadRequest, accountSetupPage{Error: problem})
		return
	}
	encoded, err := a.hash(r.Context(), r.PostForm.Get("password"))
	if err != nil {
		a.serverError(w, "hash password", err)
		return
	}
	err = a.startSession(r.Context(), w, r, func(tx *sql.Tx) (string, error) {
		used, err := a.useInvite(r.Context(), tx, inv.ID, inviteKindPassword)
		if err != nil {
			return "", err
		}
		res, err := tx.ExecContext(r.Context(), "UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ? AND password_hash = ''",
			encoded, a.now().Unix(), used)
		if err != nil {
			return "", err
		}
		if n, err := res.RowsAffected(); err != nil || n != 1 || used != userID {
			return "", errors.Join(errInviteInvalid, err)
		}
		return used, a.audit(r.Context(), tx, actor{id: used, name: username, remote: ip}, "account.password.set", used, username, "setup code")
	})
	if errors.Is(err, errInviteInvalid) {
		a.renderAccountSetup(w, http.StatusBadRequest, accountSetupPage{Error: invalid})
		return
	}
	if err != nil {
		a.serverError(w, "set up account", err)
		return
	}
	a.logger.Info("account set up", "user", username, "remote", ip)
	http.Redirect(w, r, "/", http.StatusSeeOther)
}

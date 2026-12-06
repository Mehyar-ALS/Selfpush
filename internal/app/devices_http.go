package app

import (
	"encoding/json"
	"errors"
	"html/template"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"
)

var devicesTemplate = template.Must(template.ParseFS(assets, "web/devices.html", "web/layout.html"))
var automationTemplate = template.Must(template.ParseFS(assets, "web/automation.html", "web/layout.html"))

const displayTime = "2006-01-02 15:04 UTC"

type devicesPage struct {
	Nav      navView
	Devices  []deviceView
	Pending  *enrollmentView
	New      *newEnrollmentView
	Tokens   []tokenView
	NewToken *newTokenView
	Error    string
}

type tokenView struct {
	ID, Name, Created, LastUsed string
}

// newTokenView shows a token's secret once, in the response that created it.
type newTokenView struct {
	Name, Secret, Server string
}

type deviceView struct {
	ID, Name, Added, LastSeen string
	PushRegistered            bool
	// AddedAt and LastSeenAt are the same instants for scripts to show locally.
	AddedAt, LastSeenAt string
	Avatar              avatarView
	// Online is set while the device holds Selfpush's own connection.
	Online bool
	// Settings describes the device's mirroring and SMS choices; nil until it reports them.
	Settings *settingsView
}

// settingsView is the Devices tab's text for one device's reported settings.
type settingsView struct {
	Mirror, Receive, SMS string
}

func toSettingsView(s *DeviceSettings) *settingsView {
	if s == nil {
		return nil
	}
	v := &settingsView{Mirror: "Off", Receive: "Off", SMS: "Not shared"}
	switch {
	case s.Mirror && s.MirrorApps == 0:
		v.Mirror = "On, no apps chosen"
	case s.Mirror && s.MirrorApps == 1:
		v.Mirror = "From 1 app"
	case s.Mirror:
		v.Mirror = "From " + strconv.Itoa(s.MirrorApps) + " apps"
	}
	if s.ReceiveMirrored {
		v.Receive = "On"
	}
	if s.ShareSMS {
		v.SMS = "Shared"
	}
	return v
}

type enrollmentView struct {
	ID, Created, Expires string
}

type newEnrollmentView struct {
	ID, Server, Key, Expires string
	URI                      template.URL
	QR                       template.HTML
}

type deviceJSON struct {
	ID             string    `json:"id"`
	Name           string    `json:"name"`
	CreatedAt      time.Time `json:"created_at"`
	LastSeenAt     time.Time `json:"last_seen_at"`
	PushRegistered bool      `json:"push_registered"`
	Color          string    `json:"color,omitempty"`
	Current        bool      `json:"current,omitempty"`
	// Settings is absent until the device reports them.
	Settings *DeviceSettings `json:"settings,omitempty"`
}

// principal is the caller of a JSON API request: a web session, a device
// when device is set, or an automation token when automation is set.
type principal struct {
	user       *User
	device     *Device
	automation *AutomationToken
}

func (a *Auth) registerDevices(mux *http.ServeMux) {
	mux.HandleFunc("GET /devices", a.handleDevicesPage)
	mux.HandleFunc("GET /automation", a.handleAutomationPage)
	mux.HandleFunc("POST /devices/enrollments", a.handleCreateEnrollmentPage)
	mux.HandleFunc("POST /devices/enrollments/{id}/cancel", a.handleCancelEnrollmentPage)
	mux.HandleFunc("POST /devices/{id}/revoke", a.handleRevokeDevicePage)
	mux.HandleFunc("POST /devices/tokens", a.handleCreateTokenPage)
	mux.HandleFunc("POST /devices/tokens/{id}/revoke", a.handleRevokeTokenPage)
	mux.HandleFunc("POST /api/v1/enrollments", a.handleCreateEnrollment)
	mux.HandleFunc("DELETE /api/v1/enrollments/{id}", a.handleCancelEnrollment)
	mux.HandleFunc("POST /api/v1/enrollments/exchange", a.handleExchange)
	mux.HandleFunc("GET /api/v1/devices", a.handleListDevices)
	mux.HandleFunc("GET /api/v1/devices/{id}", a.handleGetDevice)
	mux.HandleFunc("DELETE /api/v1/devices/{id}", a.handleRevokeDevice)
	mux.HandleFunc("PUT /api/v1/devices/{id}/color", a.handlePutDeviceColor)
	mux.HandleFunc("PUT /api/v1/devices/{id}/settings", a.handlePutDeviceSettings)
	mux.HandleFunc("PUT /api/v1/devices/{id}/push-endpoint", a.handlePutPushEndpoint)
	mux.HandleFunc("DELETE /api/v1/devices/{id}/push-endpoint", a.handleDeletePushEndpoint)
	a.registerCrypto(mux)
	a.registerInbox(mux)
	a.registerAttachments(mux)
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{"error": map[string]string{"code": code, "message": message}})
}

func bearerToken(r *http.Request) (string, bool) {
	header := r.Header.Get("Authorization")
	if header == "" {
		return "", false
	}
	scheme, token, _ := strings.Cut(header, " ")
	if !strings.EqualFold(scheme, "Bearer") {
		return "", true
	}
	return strings.TrimSpace(token), true
}

// authenticateAPI resolves a device bearer token, or else the web session.
// It writes the error response and returns nil when the caller is unknown.
// Automation tokens are refused here: only authenticateSender admits them.
func (a *Auth) authenticateAPI(w http.ResponseWriter, r *http.Request) *principal {
	return a.authenticateCaller(w, r, false)
}

// authenticateSender is authenticateAPI for sending a push and uploading its
// file, the only actions an automation token may take.
func (a *Auth) authenticateSender(w http.ResponseWriter, r *http.Request) *principal {
	return a.authenticateCaller(w, r, true)
}

func (a *Auth) authenticateCaller(w http.ResponseWriter, r *http.Request, allowAutomation bool) *principal {
	if token, ok := bearerToken(r); ok && isAutomationToken(token) {
		if !allowAutomation {
			writeError(w, http.StatusForbidden, "TOKEN_SCOPE", "An automation token can only send notes, links and files")
			return nil
		}
		t, user, err := a.automationForToken(r.Context(), token)
		switch {
		case errors.Is(err, errAccountDisabled):
			writeError(w, http.StatusForbidden, "ACCOUNT_DISABLED", "This account is disabled; ask an administrator")
			return nil
		case err != nil:
			a.serverError(w, "load automation token", err)
			return nil
		case t == nil:
			w.Header().Set("WWW-Authenticate", `Bearer error="invalid_token"`)
			writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "Automation token not recognized")
			return nil
		}
		return &principal{user: user, automation: t}
	}
	if token, ok := bearerToken(r); ok {
		device, user, err := a.deviceForToken(r.Context(), token)
		switch {
		case errors.Is(err, errDeviceRevoked):
			w.Header().Set("WWW-Authenticate", `Bearer error="invalid_token"`)
			writeError(w, http.StatusUnauthorized, "DEVICE_REVOKED", "This device was revoked; enroll it again with a new key")
			return nil
		case errors.Is(err, errAccountDisabled):
			// 403, not 401: the credential stays valid and works again
			// once an administrator enables the account.
			writeError(w, http.StatusForbidden, "ACCOUNT_DISABLED", "This account is disabled; ask an administrator")
			return nil
		case err != nil:
			a.serverError(w, "load device", err)
			return nil
		case device == nil:
			w.Header().Set("WWW-Authenticate", `Bearer error="invalid_token"`)
			writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "Device credential not recognized")
			return nil
		}
		return &principal{user: user, device: device}
	}
	user, err := a.currentUser(r)
	if err != nil {
		a.serverError(w, "load session", err)
		return nil
	}
	if user == nil {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "Sign in required")
		return nil
	}
	return &principal{user: user}
}

// requireWebSession rejects device credentials, so a stolen device token
// cannot mint further devices that would survive its revocation.
func (a *Auth) requireWebSession(w http.ResponseWriter, r *http.Request) *User {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return nil
	}
	if p.device != nil {
		writeError(w, http.StatusForbidden, "FORBIDDEN", "Use a signed-in web session for this action")
		return nil
	}
	return p.user
}

func toDeviceJSON(d Device, current *Device) deviceJSON {
	return deviceJSON{ID: d.ID, Name: d.Name, CreatedAt: d.CreatedAt.UTC(), LastSeenAt: d.LastSeenAt.UTC(),
		PushRegistered: d.PushRegistered, Color: d.Color, Current: current != nil && current.ID == d.ID, Settings: d.Settings}
}

func (a *Auth) rateLimitedEnrollment(w http.ResponseWriter, r *http.Request, userID string) bool {
	if a.enrollLimit.allow(userID, a.now()) {
		return false
	}
	a.logger.Warn("enrollment key generation rate limited", "remote", clientIP(r))
	w.Header().Set("Retry-After", "30")
	return true
}

func (a *Auth) handleCreateEnrollment(w http.ResponseWriter, r *http.Request) {
	user := a.requireWebSession(w, r)
	if user == nil {
		return
	}
	if a.rateLimitedEnrollment(w, r, user.ID) {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED", "Too many enrollment keys; wait and try again")
		return
	}
	e, key, err := a.createEnrollment(r.Context(), user.ID)
	if err != nil {
		a.serverError(w, "create enrollment", err)
		return
	}
	a.logger.Info("enrollment key created", "user", user.Username, "enrollment", e.ID)
	writeJSON(w, http.StatusCreated, map[string]any{
		"id":             e.ID,
		"key":            key,
		"server":         a.publicURL,
		"enrollment_uri": a.enrollmentURI(key),
		"expires_at":     e.ExpiresAt.UTC(),
	})
}

func (a *Auth) handleCancelEnrollment(w http.ResponseWriter, r *http.Request) {
	user := a.requireWebSession(w, r)
	if user == nil {
		return
	}
	switch err := a.cancelEnrollment(r.Context(), user.ID, r.PathValue("id")); {
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Enrollment key not found")
	case errors.Is(err, errEnrollmentUsed):
		writeError(w, http.StatusConflict, "ENROLLMENT_USED", "The key was already used; revoke the device instead")
	case err != nil:
		a.serverError(w, "cancel enrollment", err)
	default:
		w.WriteHeader(http.StatusNoContent)
	}
}

func (a *Auth) handleExchange(w http.ResponseWriter, r *http.Request) {
	ip := clientIP(r)
	if !a.exchangeLimit.allow(ip, a.now()) {
		a.logger.Warn("enrollment exchange rate limited", "remote", ip)
		w.Header().Set("Retry-After", "60")
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED", "Too many enrollment attempts; wait and try again")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	var req struct {
		Key  string `json:"key"`
		Name string `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Send a JSON object with key and name")
		return
	}
	name, ok := cleanDeviceName(req.Name)
	if !ok {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Device name must be 1-64 characters")
		return
	}
	device, token, user, err := a.exchangeEnrollment(r.Context(), req.Key, name)
	if err != nil {
		status, code, message := http.StatusGone, "", ""
		switch {
		case errors.Is(err, errEnrollmentInvalid):
			status, code, message = http.StatusUnauthorized, "ENROLLMENT_INVALID", "The enrollment key is not valid"
		case errors.Is(err, errEnrollmentExpired):
			code, message = "ENROLLMENT_EXPIRED", "The enrollment key expired; generate a new one"
		case errors.Is(err, errEnrollmentCancelled):
			code, message = "ENROLLMENT_CANCELLED", "The enrollment key was cancelled; generate a new one"
		case errors.Is(err, errEnrollmentUsed):
			code, message = "ENROLLMENT_USED", "The enrollment key was already used; generate a new one"
		default:
			a.serverError(w, "exchange enrollment", err)
			return
		}
		a.logger.Warn("enrollment key rejected", "reason", code, "remote", ip)
		writeError(w, status, code, message)
		return
	}
	a.logger.Info("device enrolled", "user", user.Username, "device", device.ID, "remote", ip)
	writeJSON(w, http.StatusCreated, map[string]any{
		"device":     toDeviceJSON(device, &device),
		"username":   user.Username,
		"token":      token,
		"token_type": "Bearer",
	})
}

func (a *Auth) handleListDevices(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	devices, err := a.listDevices(r.Context(), p.user.ID)
	if err != nil {
		a.serverError(w, "list devices", err)
		return
	}
	out := make([]deviceJSON, len(devices))
	for i, d := range devices {
		out[i] = toDeviceJSON(d, p.device)
	}
	writeJSON(w, http.StatusOK, map[string]any{"devices": out})
}

func (a *Auth) handleGetDevice(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	d, err := a.getDevice(r.Context(), p.user.ID, r.PathValue("id"))
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Device not found")
		return
	}
	if err != nil {
		a.serverError(w, "get device", err)
		return
	}
	writeJSON(w, http.StatusOK, toDeviceJSON(d, p.device))
}

// handlePutDeviceColor lets any of the user's devices, or a web session, set
// the color every device of the account shows a device in.
func (a *Auth) handlePutDeviceColor(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	var req struct {
		Color string `json:"color"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || !slices.Contains(deviceColors, req.Color) {
		writeError(w, http.StatusBadRequest, "INVALID_COLOR", "Send a JSON object with color, one of "+strings.Join(deviceColors, ", "))
		return
	}
	id := r.PathValue("id")
	switch err := a.setDeviceColor(r.Context(), p.user.ID, id, req.Color); {
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Device not found")
	case err != nil:
		a.serverError(w, "set device color", err)
	default:
		// Open apps refresh their device list on the hint.
		a.live.notify(p.user.ID)
		w.WriteHeader(http.StatusNoContent)
	}
}

// handlePutDeviceSettings lets a device report the summary of its own
// mirroring and SMS choices. Only the device itself knows them, so web
// sessions and other devices are refused.
func (a *Auth) handlePutDeviceSettings(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	id := r.PathValue("id")
	if p.device == nil || p.device.ID != id {
		writeError(w, http.StatusForbidden, "FORBIDDEN", "Only the device itself can report its settings")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	var req struct {
		Mirror          *bool `json:"mirror"`
		MirrorApps      *int  `json:"mirror_apps"`
		ReceiveMirrored *bool `json:"receive_mirrored"`
		ShareSMS        *bool `json:"share_sms"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Mirror == nil || req.MirrorApps == nil ||
		req.ReceiveMirrored == nil || req.ShareSMS == nil || *req.MirrorApps < 0 || *req.MirrorApps > maxMirrorApps {
		writeError(w, http.StatusBadRequest, "INVALID_SETTINGS",
			"Send a JSON object with mirror, receive_mirrored and share_sms (true or false) and mirror_apps (0 to 10000)")
		return
	}
	s := DeviceSettings{Mirror: *req.Mirror, MirrorApps: *req.MirrorApps, ReceiveMirrored: *req.ReceiveMirrored, ShareSMS: *req.ShareSMS}
	switch err := a.setDeviceSettings(r.Context(), p.user.ID, id, s); {
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Device not found")
	case err != nil:
		a.serverError(w, "set device settings", err)
	default:
		a.live.notify(p.user.ID)
		w.WriteHeader(http.StatusNoContent)
	}
}

// handleRevokeDevice lets a web session revoke any of its user's devices and
// a device revoke only itself.
func (a *Auth) handleRevokeDevice(w http.ResponseWriter, r *http.Request) {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return
	}
	id := r.PathValue("id")
	if p.device != nil && p.device.ID != id {
		writeError(w, http.StatusForbidden, "FORBIDDEN", "A device can revoke only itself")
		return
	}
	switch err := a.revokeDevice(r.Context(), p.user.ID, id); {
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Device not found")
	case err != nil:
		a.serverError(w, "revoke device", err)
	default:
		a.logger.Info("device revoked", "user", p.user.Username, "device", id, "by_device", p.device != nil)
		w.WriteHeader(http.StatusNoContent)
	}
}

// webUser returns the signed-in user, or redirects to sign-in and returns nil.
func (a *Auth) webUser(w http.ResponseWriter, r *http.Request) *User {
	user, err := a.currentUser(r)
	if err != nil {
		a.serverError(w, "load session", err)
		return nil
	}
	if user == nil {
		http.Redirect(w, r, "/login", http.StatusSeeOther)
	}
	return user
}

func (a *Auth) renderDevices(w http.ResponseWriter, r *http.Request, status int, user *User, page devicesPage) {
	devices, err := a.listDevices(r.Context(), user.ID)
	if err != nil {
		a.serverError(w, "list devices", err)
		return
	}
	page.Nav = a.nav(r, user, tabDevices)
	online, now, loc := a.live.connected(user.ID), a.now(), zoneOf(r)
	for _, d := range devices {
		page.Devices = append(page.Devices, deviceView{ID: d.ID, Name: d.Name, PushRegistered: d.PushRegistered,
			Added: dateTime(d.CreatedAt, loc), LastSeen: ago(d.LastSeenAt, now, loc),
			AddedAt: d.CreatedAt.UTC().Format(time.RFC3339), LastSeenAt: d.LastSeenAt.UTC().Format(time.RFC3339),
			Avatar: deviceAvatar(d.Name, d.Color), Online: online[d.ID], Settings: toSettingsView(d.Settings)})
	}
	if page.New == nil {
		pending, err := a.pendingEnrollment(r.Context(), user.ID)
		if err != nil {
			a.serverError(w, "load enrollment", err)
			return
		}
		if pending != nil {
			page.Pending = &enrollmentView{ID: pending.ID,
				Created: pending.CreatedAt.UTC().Format(displayTime), Expires: pending.ExpiresAt.UTC().Format(displayTime)}
		}
	}
	a.render(w, status, devicesTemplate, page)
}

func (a *Auth) handleDevicesPage(w http.ResponseWriter, r *http.Request) {
	if user := a.webUser(w, r); user != nil {
		a.renderDevices(w, r, http.StatusOK, user, devicesPage{})
	}
}

func (a *Auth) renderAutomation(w http.ResponseWriter, r *http.Request, status int, user *User, page devicesPage) {
	page.Nav = a.nav(r, user, tabAutomation)
	tokens, err := a.listAutomationTokens(r.Context(), user.ID)
	if err != nil {
		a.serverError(w, "list automation tokens", err)
		return
	}
	for _, t := range tokens {
		v := tokenView{ID: t.ID, Name: t.Name, Created: t.CreatedAt.UTC().Format(displayTime), LastUsed: "never"}
		if !t.LastUsedAt.IsZero() {
			v.LastUsed = t.LastUsedAt.UTC().Format(displayTime)
		}
		page.Tokens = append(page.Tokens, v)
	}
	a.render(w, status, automationTemplate, page)
}

func (a *Auth) handleAutomationPage(w http.ResponseWriter, r *http.Request) {
	if user := a.webUser(w, r); user != nil {
		a.renderAutomation(w, r, http.StatusOK, user, devicesPage{})
	}
}

// handleCreateEnrollmentPage shows the new key in the POST response only, so
// it never appears in a URL, browser history, or a cached page.
func (a *Auth) handleCreateEnrollmentPage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	if a.rateLimitedEnrollment(w, r, user.ID) {
		a.renderDevices(w, r, http.StatusTooManyRequests, user,
			devicesPage{Error: "Too many enrollment keys. Wait a minute and try again."})
		return
	}
	e, key, err := a.createEnrollment(r.Context(), user.ID)
	if err != nil {
		a.serverError(w, "create enrollment", err)
		return
	}
	uri := a.enrollmentURI(key)
	code, err := qrSVG(uri)
	if err != nil {
		a.serverError(w, "render enrollment QR code", err)
		return
	}
	a.logger.Info("enrollment key created", "user", user.Username, "enrollment", e.ID)
	a.renderDevices(w, r, http.StatusOK, user, devicesPage{New: &newEnrollmentView{
		ID: e.ID, Server: a.publicURL, Key: key, Expires: e.ExpiresAt.UTC().Format(displayTime),
		URI: template.URL(uri), QR: code,
	}})
}

func (a *Auth) handleCancelEnrollmentPage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	switch err := a.cancelEnrollment(r.Context(), user.ID, r.PathValue("id")); {
	case errors.Is(err, errNotFound):
		a.renderDevices(w, r, http.StatusNotFound, user, devicesPage{Error: "That enrollment key no longer exists."})
	case errors.Is(err, errEnrollmentUsed):
		a.renderDevices(w, r, http.StatusConflict, user,
			devicesPage{Error: "That key was already used. Revoke the device below if you did not enroll it."})
	case err != nil:
		a.serverError(w, "cancel enrollment", err)
	default:
		http.Redirect(w, r, "/devices", http.StatusSeeOther)
	}
}

func (a *Auth) handleRevokeDevicePage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	id := r.PathValue("id")
	switch err := a.revokeDevice(r.Context(), user.ID, id); {
	case errors.Is(err, errNotFound):
		a.renderDevices(w, r, http.StatusNotFound, user, devicesPage{Error: "That device no longer exists."})
	case err != nil:
		a.serverError(w, "revoke device", err)
	default:
		a.logger.Info("device revoked", "user", user.Username, "device", id, "by_device", false)
		http.Redirect(w, r, "/devices", http.StatusSeeOther)
	}
}

// handleCreateTokenPage shows the new token in the POST response only, like
// an enrollment key, so it never appears in a URL or a cached page.
func (a *Auth) handleCreateTokenPage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	name, ok := cleanDeviceName(r.PostFormValue("name"))
	if !ok {
		a.renderAutomation(w, r, http.StatusBadRequest, user,
			devicesPage{Error: "Give the token a name of 1 to 64 characters, such as the script that uses it."})
		return
	}
	t, secret, err := a.createAutomationToken(r.Context(), user.ID, name)
	if errors.Is(err, errTooManyTokens) {
		a.renderAutomation(w, r, http.StatusConflict, user,
			devicesPage{Error: "You have the most automation tokens allowed. Revoke one you no longer use first."})
		return
	}
	if err != nil {
		a.serverError(w, "create automation token", err)
		return
	}
	a.logger.Info("automation token created", "user", user.Username, "token", t.ID)
	a.renderAutomation(w, r, http.StatusOK, user, devicesPage{NewToken: &newTokenView{Name: t.Name, Secret: secret, Server: a.publicURL}})
}

func (a *Auth) handleRevokeTokenPage(w http.ResponseWriter, r *http.Request) {
	user := a.webUser(w, r)
	if user == nil {
		return
	}
	id := r.PathValue("id")
	switch err := a.revokeAutomationToken(r.Context(), user.ID, id); {
	case errors.Is(err, errNotFound):
		a.renderAutomation(w, r, http.StatusNotFound, user, devicesPage{Error: "That automation token no longer exists."})
	case err != nil:
		a.serverError(w, "revoke automation token", err)
	default:
		a.logger.Info("automation token revoked", "user", user.Username, "token", id)
		http.Redirect(w, r, "/automation", http.StatusSeeOther)
	}
}

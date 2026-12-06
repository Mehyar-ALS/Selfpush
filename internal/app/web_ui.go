package app

import (
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"strings"
	"time"
	// Time zones for local times, even in a container without zoneinfo.
	_ "time/tzdata"
)

// The signed-in website shares its navigation and theme controls in layout.html.
const (
	tabPushes     = "pushes"
	tabDevices    = "devices"
	tabAutomation = "automation"
	tabAdmin      = "admin"
)

// zoneCookie holds the browser's time zone, set by app.js, so pages show
// local times. Without it times are in UTC.
const zoneCookie = "tz"

// zoneOf returns the browser's time zone, or UTC when it is unknown.
func zoneOf(r *http.Request) *time.Location {
	if c, err := r.Cookie(zoneCookie); err == nil && c.Value != "" && len(c.Value) <= 64 {
		if loc, err := time.LoadLocation(c.Value); err == nil {
			return loc
		}
	}
	return time.UTC
}

// clock shows t as a time of day in loc, marking UTC.
func clock(t time.Time, loc *time.Location) string {
	if loc == time.UTC {
		return t.UTC().Format("15:04 UTC")
	}
	return t.In(loc).Format("15:04")
}

// dateTime shows t as a date and time in loc, marking UTC.
func dateTime(t time.Time, loc *time.Location) string {
	if loc == time.UTC {
		return t.UTC().Format("2 Jan 2006, 15:04 UTC")
	}
	return t.In(loc).Format("2 Jan 2006, 15:04")
}

// ago says how long before now t was, in words.
func ago(t, now time.Time, loc *time.Location) string {
	d := now.Sub(t)
	switch {
	case d < time.Minute:
		return "just now"
	case d < time.Hour:
		return fmt.Sprintf("%d min ago", int(d/time.Minute))
	case d < 24*time.Hour:
		if h := int(d / time.Hour); h > 1 {
			return fmt.Sprintf("%d hours ago", h)
		}
		return "1 hour ago"
	case d < 7*24*time.Hour:
		if n := int(d / (24 * time.Hour)); n > 1 {
			return fmt.Sprintf("%d days ago", n)
		}
		return "yesterday"
	}
	return "on " + t.In(loc).Format("2 Jan 2006")
}

// themeCookie keeps the website's color scheme when the user picks one;
// without it the site follows the browser.
const themeCookie = "theme"

// navView is what the shared top bar shows.
type navView struct {
	Name, Version, Tab, Theme string
	// Back is where choosing a theme returns to.
	Back string
	// Link is "available" or "linked" when the account can be linked to Authelia.
	Link    string
	User    *User
	Devices []sidebarDevice
}

type sidebarDevice struct {
	ID, Name string
	Online   bool
}

// Initial is the signed-in user's first letter, for the account button.
func (n navView) Initial() string {
	return deviceAvatar(n.User.Username, "").Initial
}

// ColorScheme is the content of the page's color-scheme meta element.
func (n navView) ColorScheme() string {
	if n.Theme == "" {
		return "light dark"
	}
	return n.Theme
}

func (a *Auth) nav(r *http.Request, user *User, tab string) navView {
	back := r.URL.RequestURI()
	if r.Method != http.MethodGet {
		back = map[string]string{tabPushes: "/inbox", tabDevices: "/devices", tabAutomation: "/automation", tabAdmin: "/admin"}[tab]
	}
	link, err := a.linkState(r.Context(), user)
	if err != nil {
		a.logger.Error("load link state", "error", err)
	}
	n := navView{Name: DisplayName, Version: releaseName(a.version), Tab: tab, Theme: themeOf(r), Back: back,
		Link: link, User: user}
	devices, err := a.listDevices(r.Context(), user.ID)
	if err == nil {
		online := a.live.connected(user.ID)
		for _, d := range devices {
			n.Devices = append(n.Devices, sidebarDevice{ID: d.ID, Name: d.Name, Online: online[d.ID]})
		}
	} else {
		a.logger.Error("load sidebar devices", "error", err)
	}
	return n
}

// releaseName shows a release version as "v0.6.1"; other builds keep their name.
func releaseName(version string) string {
	if version != "" && version[0] >= '0' && version[0] <= '9' {
		return "v" + version
	}
	return version
}

func themeOf(r *http.Request) string {
	if c, err := r.Cookie(themeCookie); err == nil && (c.Value == "light" || c.Value == "dark") {
		return c.Value
	}
	return ""
}

func (a *Auth) registerUI(mux *http.ServeMux) {
	mux.HandleFunc("POST /theme", a.handleTheme)
	mux.HandleFunc("GET /app.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		http.ServeFileFS(w, r, assets, "web/app.js")
	})
	mux.HandleFunc("GET /api/v1/attachments/{id}/preview", a.handlePreviewAttachment)
}

// handleTheme stores the chosen color scheme and returns to the page it was
// chosen on. "auto" forgets the choice, so the site follows the browser again.
func (a *Auth) handleTheme(w http.ResponseWriter, r *http.Request) {
	c := &http.Cookie{Name: themeCookie, Path: "/", HttpOnly: true, Secure: a.secure, SameSite: http.SameSiteLaxMode}
	switch theme := r.FormValue("theme"); theme {
	case "light", "dark":
		c.Value, c.MaxAge = theme, 400*24*60*60
	default:
		c.MaxAge = -1
	}
	http.SetCookie(w, c)
	http.Redirect(w, r, localPath(r.FormValue("back")), http.StatusSeeOther)
}

// localPath returns path if it is a path on this site, and "/" otherwise, so
// a form can't send the browser elsewhere.
func localPath(path string) string {
	if !strings.HasPrefix(path, "/") || strings.HasPrefix(path, "//") || strings.ContainsAny(path, "\\\r\n") {
		return "/"
	}
	return path
}

// previewTypes are the image types shown inline in the pushes list. The type
// is read from the file's own bytes, never from what the uploader declared.
var previewTypes = map[string]bool{"image/png": true, "image/jpeg": true, "image/gif": true, "image/webp": true}

// previewable reports whether a file declared as mediaType may have a preview.
func previewable(mediaType string) bool { return previewTypes[mediaType] }

// handlePreviewAttachment serves an image file inline so the pushes list can
// show it. Anything that is not a common image format is refused, and the
// response keeps the download sandbox.
func (a *Auth) handlePreviewAttachment(w http.ResponseWriter, r *http.Request) {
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
	head := make([]byte, 512)
	n, err := io.ReadFull(file, head)
	if err != nil && !errors.Is(err, io.ErrUnexpectedEOF) && !errors.Is(err, io.EOF) {
		a.serverError(w, "read attachment", err)
		return
	}
	kind := http.DetectContentType(head[:n])
	if !previewTypes[kind] {
		writeError(w, http.StatusUnsupportedMediaType, "NO_PREVIEW", "This file has no preview")
		return
	}
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		a.serverError(w, "rewind attachment", err)
		return
	}
	h := w.Header()
	h.Set("Content-Type", kind)
	h.Set("Content-Disposition", mime.FormatMediaType("inline", map[string]string{"filename": f.Name}))
	h.Set("Content-Security-Policy", downloadCSP)
	h.Set("Cache-Control", "private, max-age=86400")
	h.Set("ETag", `"`+f.SHA256+`"`)
	http.ServeContent(w, r, "", time.Time{}, file)
}

// previewURL is where the pushes list loads an image attachment from.
func previewURL(id string) string { return "/api/v1/attachments/" + id + "/preview" }

package app

import (
	"strings"
	"testing"
	"time"
)

func TestConfigSettingsReadable(t *testing.T) {
	cfg := Config{
		LoginMode: LoginLocal, PublicURL: "https://push.example", ListenAddr: ":8080", DataDir: "/data",
		UploadMaxBytes: 95 << 20, UploadRetention: 30 * 24 * time.Hour, EnvelopeRetention: 24 * time.Hour,
		OIDC: &OIDCConfig{Issuer: "https://auth.example", ClientID: "selfpush", ClientSecret: "hunter2", AdminGroups: []string{"admins"}},
	}
	values := map[string]string{}
	for _, g := range configSettings(cfg) {
		for _, s := range g.Settings {
			values[s.Label] = s.Value
			if strings.Contains(s.Value, "hunter2") {
				t.Fatalf("%s shows the client secret", s.Label)
			}
		}
	}
	for label, want := range map[string]string{
		"How people sign in":        "Username and password; accounts can be linked to Authelia",
		"Password reset":            "Off",
		"Largest file":              "95 MB",
		"Groups allowed to sign in": "None",
		"Listens on":                "Port 8080 on every network interface",
		"Encrypted items wait for their device for": "Up to 1 day",
		"Push servers on private networks":          "Not allowed",
	} {
		if values[label] != want {
			t.Errorf("%s = %q, want %q", label, values[label], want)
		}
	}
	if got := listenLabel("127.0.0.1:9000"); got != "Port 9000 on 127.0.0.1" {
		t.Errorf("listenLabel = %q", got)
	}
}

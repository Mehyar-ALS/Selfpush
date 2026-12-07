// Command oidcop is a fake OpenID provider for comparing the Go and Rust
// servers: discovery, JWKS, an authorize endpoint that approves at once,
// token and UserInfo. POST /control sets who the next sign-in is and how the
// responses are spoiled. Test use only.
package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/sha512"
	"encoding/base64"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/go-jose/go-jose/v4"
)

const (
	clientID     = "selfpush"
	clientSecret = "test-client-secret-of-at-least-32-bytes"
)

// control is the behaviour of the next responses.
type control struct {
	Sub      string         `json:"sub"`
	Username string         `json:"username"`
	Groups   []string       `json:"groups"`
	Claims   map[string]any `json:"claims"`   // ID token claims to set; null deletes
	UserInfo map[string]any `json:"userinfo"` // UserInfo claims to set; null deletes
	Error    string         `json:"error"`    // authorize answers with this error
	Down     bool           `json:"down"`     // every endpoint answers 502
	HMAC     bool           `json:"hmac"`     // sign with HS256 and the client secret
	Rotate   bool           `json:"rotate"`   // sign with a new key, published with the old
	ES512    bool           `json:"es512"`    // sign the ID token with the published P-521 key
	Signed   string         `json:"signed"`   // UserInfo as a JWT: "good", or "forged" with an unpublished key
}

type grant struct {
	sub, username, nonce, challenge, redirect string
	groups                                    []string
}

type op struct {
	issuer string
	mu     sync.Mutex
	ctl    control
	keys   []jose.JSONWebKey
	sign   jose.JSONWebKey
	p521   jose.JSONWebKey
	codes  map[string]grant
	tokens map[string]grant
}

func newKey() jose.JSONWebKey {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		log.Fatal(err)
	}
	return jose.JSONWebKey{Key: priv, KeyID: rand.Text(), Algorithm: string(jose.ES256), Use: "sig"}
}

func newP521() jose.JSONWebKey {
	priv, err := ecdsa.GenerateKey(elliptic.P521(), rand.Reader)
	if err != nil {
		log.Fatal(err)
	}
	return jose.JSONWebKey{Key: priv, KeyID: rand.Text(), Algorithm: string(jose.ES512), Use: "sig"}
}

// signJWT signs claims with key and returns the compact form.
func signJWT(key jose.SigningKey, claims any) string {
	signer, err := jose.NewSigner(key, (&jose.SignerOptions{}).WithType("JWT"))
	if err != nil {
		log.Fatal(err)
	}
	payload, _ := json.Marshal(claims)
	jws, err := signer.Sign(payload)
	if err != nil {
		log.Fatal(err)
	}
	raw, _ := jws.CompactSerialize()
	return raw
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(v)
}

func (o *op) authorize(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	o.mu.Lock()
	ctl := o.ctl
	code := rand.Text()
	o.codes[code] = grant{sub: ctl.Sub, username: ctl.Username, groups: ctl.Groups, nonce: q.Get("nonce"),
		challenge: q.Get("code_challenge"), redirect: q.Get("redirect_uri")}
	o.mu.Unlock()
	back := url.Values{"state": {q.Get("state")}, "iss": {o.issuer}}
	if ctl.Error != "" {
		back.Set("error", ctl.Error)
	} else {
		back.Set("code", code)
	}
	http.Redirect(w, r, q.Get("redirect_uri")+"?"+back.Encode(), http.StatusFound)
}

func (o *op) token(w http.ResponseWriter, r *http.Request) {
	id, secret, ok := r.BasicAuth()
	if !ok || id != clientID || secret != clientSecret {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "invalid_client"})
		return
	}
	o.mu.Lock()
	defer o.mu.Unlock()
	code := r.PostFormValue("code")
	g, found := o.codes[code]
	delete(o.codes, code)
	sum := sha256.Sum256([]byte(r.PostFormValue("code_verifier")))
	if r.PostFormValue("grant_type") != "authorization_code" || !found || r.PostFormValue("redirect_uri") != g.redirect ||
		base64.RawURLEncoding.EncodeToString(sum[:]) != g.challenge {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_grant"})
		return
	}
	access := rand.Text()
	o.tokens[access] = g
	atHash := sha256.Sum256([]byte(access))
	atHashLen := 16
	if o.ctl.ES512 {
		h := sha512.Sum512([]byte(access))
		atHash = [32]byte{}
		copy(atHash[:], h[:32])
		atHashLen = 32
	}
	now := time.Now()
	claims := map[string]any{
		"iss": o.issuer, "sub": g.sub, "aud": clientID, "iat": now.Unix(),
		"exp": now.Add(5 * time.Minute).Unix(), "nonce": g.nonce,
		"at_hash": base64.RawURLEncoding.EncodeToString(atHash[:atHashLen]),
	}
	for k, v := range o.ctl.Claims {
		if v == nil {
			delete(claims, k)
		} else if f, ok := v.(float64); ok && (k == "exp" || k == "nbf" || k == "iat") {
			claims[k] = now.Unix() + int64(f) // times are offsets from now
		} else {
			claims[k] = v
		}
	}
	key := jose.SigningKey{Algorithm: jose.ES256, Key: o.sign}
	switch {
	case o.ctl.HMAC:
		key = jose.SigningKey{Algorithm: jose.HS256, Key: []byte(clientSecret)}
	case o.ctl.ES512:
		key = jose.SigningKey{Algorithm: jose.ES512, Key: o.p521}
	}
	raw := signJWT(key, claims)
	writeJSON(w, http.StatusOK, map[string]any{"access_token": access, "token_type": "Bearer", "expires_in": 300, "id_token": raw})
}

func (o *op) userinfo(w http.ResponseWriter, r *http.Request) {
	o.mu.Lock()
	defer o.mu.Unlock()
	g, ok := o.tokens[strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")]
	if !ok {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	info := map[string]any{"sub": g.sub, "preferred_username": g.username, "groups": g.groups}
	for k, v := range o.ctl.UserInfo {
		if v == nil {
			delete(info, k)
		} else {
			info[k] = v
		}
	}
	switch o.ctl.Signed {
	case "good":
		w.Header().Set("Content-Type", "application/jwt")
		io.WriteString(w, signJWT(jose.SigningKey{Algorithm: jose.ES256, Key: o.sign}, info))
		return
	case "forged":
		w.Header().Set("Content-Type", "application/jwt")
		io.WriteString(w, signJWT(jose.SigningKey{Algorithm: jose.ES256, Key: newKey()}, info))
		return
	}
	writeJSON(w, http.StatusOK, info)
}

func main() {
	addr := os.Getenv("OP_ADDR")
	o := &op{issuer: "http://" + addr, codes: map[string]grant{}, tokens: map[string]grant{}}
	o.sign = newKey()
	o.p521 = newP521()
	o.keys = []jose.JSONWebKey{o.sign.Public(), o.p521.Public()}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /.well-known/openid-configuration", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{
			"issuer": o.issuer, "authorization_endpoint": o.issuer + "/authorize",
			"token_endpoint": o.issuer + "/token", "userinfo_endpoint": o.issuer + "/userinfo",
			"jwks_uri": o.issuer + "/jwks", "response_types_supported": []string{"code"},
			"subject_types_supported":               []string{"public"},
			"id_token_signing_alg_values_supported": []string{"ES256", "ES512", "HS256"},
			"code_challenge_methods_supported":      []string{"S256"},
		})
	})
	mux.HandleFunc("GET /jwks", func(w http.ResponseWriter, r *http.Request) {
		o.mu.Lock()
		defer o.mu.Unlock()
		writeJSON(w, http.StatusOK, jose.JSONWebKeySet{Keys: o.keys})
	})
	mux.HandleFunc("GET /authorize", o.authorize)
	mux.HandleFunc("POST /token", o.token)
	mux.HandleFunc("GET /userinfo", o.userinfo)
	control := func(w http.ResponseWriter, r *http.Request) {
		var c control
		if err := json.NewDecoder(r.Body).Decode(&c); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		o.mu.Lock()
		if c.Rotate {
			o.sign = newKey()
			o.keys = append(o.keys, o.sign.Public())
		}
		o.ctl = c
		o.mu.Unlock()
		w.WriteHeader(http.StatusNoContent)
	}
	log.Fatal(http.ListenAndServe(addr, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/control" && r.Method == http.MethodPost {
			control(w, r)
			return
		}
		o.mu.Lock()
		down := o.ctl.Down
		o.mu.Unlock()
		if down {
			http.Error(w, "down", http.StatusBadGateway)
			return
		}
		mux.ServeHTTP(w, r)
	})))
}

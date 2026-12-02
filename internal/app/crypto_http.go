package app

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"
)

const cryptoKeySize = 32

type cryptoKeyRequest struct {
	EncryptionPublicKey string `json:"encryption_public_key"`
	SigningPublicKey    string `json:"signing_public_key"`
}

type cryptoDeviceJSON struct {
	ID                  string    `json:"id"`
	Name                string    `json:"name"`
	CreatedAt           time.Time `json:"created_at"`
	CryptoReady         bool      `json:"crypto_ready"`
	EncryptionKeyID     string    `json:"encryption_key_id,omitempty"`
	EncryptionPublicKey string    `json:"encryption_public_key,omitempty"`
	SigningKeyID        string    `json:"signing_key_id,omitempty"`
	SigningPublicKey    string    `json:"signing_public_key,omitempty"`
}

func (a *Auth) registerCrypto(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/crypto/roster", a.handleCryptoRoster)
	mux.HandleFunc("PUT /api/v1/devices/{id}/crypto-keys", a.handleRegisterCryptoKeys)
}

func (a *Auth) cryptoDevicePrincipal(w http.ResponseWriter, r *http.Request) *principal {
	p := a.authenticateAPI(w, r)
	if p == nil {
		return nil
	}
	if p.device == nil {
		writeError(w, http.StatusForbidden, "FORBIDDEN", "Use an enrolled device credential for this action")
		return nil
	}
	return p
}

func (a *Auth) handleCryptoRoster(w http.ResponseWriter, r *http.Request) {
	p := a.cryptoDevicePrincipal(w, r)
	if p == nil {
		return
	}
	instanceID, devices, err := a.cryptoRoster(r.Context(), p.user.ID)
	switch {
	case errors.Is(err, errCryptoAccountScope):
		writeError(w, http.StatusConflict, "CRYPTO_SINGLE_ACCOUNT_REQUIRED",
			"Encrypted device sharing requires exactly one enabled account")
		return
	case err != nil:
		a.serverError(w, "load crypto device roster", err)
		return
	}
	out := make([]cryptoDeviceJSON, 0, len(devices))
	for _, d := range devices {
		item := cryptoDeviceJSON{ID: d.ID, Name: d.Name, CreatedAt: time.Unix(d.CreatedAt, 0).UTC()}
		if len(d.EncryptionPublicKey) != 0 && len(d.SigningPublicKey) != 0 {
			item.CryptoReady = true
			item.EncryptionKeyID = cryptoKeyID(d.EncryptionPublicKey)
			item.EncryptionPublicKey = base64.RawURLEncoding.EncodeToString(d.EncryptionPublicKey)
			item.SigningKeyID = cryptoKeyID(d.SigningPublicKey)
			item.SigningPublicKey = base64.RawURLEncoding.EncodeToString(d.SigningPublicKey)
		}
		out = append(out, item)
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"server_instance_id": instanceID,
		"devices":            out,
	})
}

func decodeCryptoPublicKey(value string) ([]byte, bool) {
	key, err := base64.RawURLEncoding.Strict().DecodeString(value)
	if err != nil || len(key) != cryptoKeySize || base64.RawURLEncoding.EncodeToString(key) != value {
		return nil, false
	}
	return key, true
}

func (a *Auth) handleRegisterCryptoKeys(w http.ResponseWriter, r *http.Request) {
	p := a.cryptoDevicePrincipal(w, r)
	if p == nil {
		return
	}
	if p.device.ID != r.PathValue("id") {
		writeError(w, http.StatusForbidden, "FORBIDDEN", "A device can register keys only for itself")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	var req cryptoKeyRequest
	decoder := json.NewDecoder(r.Body)
	if err := decoder.Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Send both public keys as unpadded base64url")
		return
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Send one JSON object with both public keys")
		return
	}
	encryptionKey, encryptionOK := decodeCryptoPublicKey(req.EncryptionPublicKey)
	signingKey, signingOK := decodeCryptoPublicKey(req.SigningPublicKey)
	if !encryptionOK || !signingOK {
		writeError(w, http.StatusBadRequest, "INVALID_PUBLIC_KEY", "Each public key must be 32 bytes in unpadded base64url")
		return
	}
	err := a.registerCryptoKeys(r.Context(), p.user.ID, p.device.ID, encryptionKey, signingKey)
	switch {
	case errors.Is(err, errCryptoPublicKeysInvalid):
		writeError(w, http.StatusBadRequest, "INVALID_PUBLIC_KEY", "Encryption and signing keys must be different")
	case errors.Is(err, errCryptoAccountScope):
		writeError(w, http.StatusConflict, "CRYPTO_SINGLE_ACCOUNT_REQUIRED",
			"Encrypted device sharing requires exactly one enabled account")
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Active device not found")
	case errors.Is(err, errCryptoKeyInUse):
		writeError(w, http.StatusConflict, "CRYPTO_KEY_IN_USE", "A different device already registered one of these keys")
	case errors.Is(err, errCryptoKeysRegistered):
		writeError(w, http.StatusConflict, "CRYPTO_KEYS_ALREADY_REGISTERED", "Revoke and re-enroll the device to replace its keys")
	case err != nil:
		a.serverError(w, "register device crypto keys", err)
	default:
		w.WriteHeader(http.StatusNoContent)
	}
}

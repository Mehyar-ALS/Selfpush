package app

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"
	"time"
)

const cryptoKeySize = 32

type cryptoKeyRequest struct {
	EncryptionPublicKey string `json:"encryption_public_key"`
	SigningPublicKey    string `json:"signing_public_key"`
}

type cryptoDeviceJSON struct {
	ID                  string            `json:"id"`
	Name                string            `json:"name"`
	CreatedAt           time.Time         `json:"created_at"`
	CryptoReady         bool              `json:"crypto_ready"`
	EncryptionKeyID     string            `json:"encryption_key_id,omitempty"`
	EncryptionPublicKey string            `json:"encryption_public_key,omitempty"`
	SigningKeyID        string            `json:"signing_key_id,omitempty"`
	SigningPublicKey    string            `json:"signing_public_key,omitempty"`
	Vouches             []cryptoVouchJSON `json:"vouches"`
}

type cryptoVouchJSON struct {
	By        string `json:"by"`
	Signature string `json:"signature"`
}

type vouchRequest struct {
	Signature string `json:"signature"`
}

type pairingMessageRequest struct {
	To   string `json:"to"`
	Body string `json:"body"`
}

type pairingMessageJSON struct {
	From string `json:"from"`
	Body string `json:"body"`
}

func (a *Auth) registerCrypto(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/crypto/roster", a.handleCryptoRoster)
	mux.HandleFunc("PUT /api/v1/devices/{id}/crypto-keys", a.handleRegisterCryptoKeys)
	mux.HandleFunc("PUT /api/v1/crypto/vouches/{subject}", a.handleVouch)
	mux.HandleFunc("POST /api/v1/crypto/pairing-messages", a.handleSendPairingMessage)
	mux.HandleFunc("GET /api/v1/crypto/pairing-messages", a.handleTakePairingMessages)
	mux.HandleFunc("POST /api/v1/crypto/envelopes", a.handleSendEnvelopes)
	mux.HandleFunc("GET /api/v1/crypto/envelopes", a.handleListEnvelopes)
	mux.HandleFunc("DELETE /api/v1/crypto/envelopes/{id}", a.handleAckEnvelope)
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
	if err != nil {
		a.serverError(w, "load crypto device roster", err)
		return
	}
	out := make([]cryptoDeviceJSON, 0, len(devices))
	for _, d := range devices {
		item := cryptoDeviceJSON{
			ID: d.ID, Name: d.Name, CreatedAt: time.Unix(d.CreatedAt, 0).UTC(),
			Vouches: make([]cryptoVouchJSON, 0, len(d.Vouches)),
		}
		for _, v := range d.Vouches {
			item.Vouches = append(item.Vouches, cryptoVouchJSON{
				By: v.VoucherID, Signature: base64.RawURLEncoding.EncodeToString(v.Signature),
			})
		}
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
	var req cryptoKeyRequest
	if !decodeOneJSON(w, r, &req, "Send one JSON object with both public keys as unpadded base64url") {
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

// decodeOneJSON reads exactly one JSON object into v, or writes a 400.
func decodeOneJSON(w http.ResponseWriter, r *http.Request, v any, message string) bool {
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	decoder := json.NewDecoder(r.Body)
	if err := decoder.Decode(v); err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", message)
		return false
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", message)
		return false
	}
	return true
}

func decodeCanonicalBase64URL(value string) ([]byte, bool) {
	data, err := base64.RawURLEncoding.Strict().DecodeString(value)
	if err != nil || base64.RawURLEncoding.EncodeToString(data) != value {
		return nil, false
	}
	return data, true
}

func (a *Auth) handleVouch(w http.ResponseWriter, r *http.Request) {
	p := a.cryptoDevicePrincipal(w, r)
	if p == nil {
		return
	}
	var req vouchRequest
	if !decodeOneJSON(w, r, &req, "Send one JSON object with the signature") {
		return
	}
	signature, ok := decodeCanonicalBase64URL(req.Signature)
	if !ok || len(signature) != vouchSignatureSize {
		writeError(w, http.StatusBadRequest, "INVALID_SIGNATURE", "The signature must be 64 bytes in unpadded base64url")
		return
	}
	err := a.storeVouch(r.Context(), p.user.ID, p.device.ID, r.PathValue("subject"), signature)
	switch {
	case errors.Is(err, errCryptoInvalidRequest):
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "A device can't vouch for itself")
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Active device not found")
	case errors.Is(err, errCryptoNotReady):
		writeError(w, http.StatusConflict, "CRYPTO_NOT_READY", "Both devices need registered keys")
	case err != nil:
		a.serverError(w, "store device vouch", err)
	default:
		// The other devices accept the vouched device on their next sync; wake them for it.
		endpoints, err := a.cryptoWakeEndpoints(r.Context(), p.user.ID, p.device.ID)
		if err != nil {
			a.logger.Warn("find devices to wake for a vouch", "error", err)
		}
		a.live.notify(p.user.ID)
		a.wakeDevices(endpoints)
		w.WriteHeader(http.StatusNoContent)
	}
}

func (a *Auth) handleSendPairingMessage(w http.ResponseWriter, r *http.Request) {
	p := a.cryptoDevicePrincipal(w, r)
	if p == nil {
		return
	}
	var req pairingMessageRequest
	if !decodeOneJSON(w, r, &req, "Send one JSON object with the recipient and body") {
		return
	}
	body, ok := decodeCanonicalBase64URL(req.Body)
	if !ok || len(body) == 0 || len(body) > pairingMessageMaxBytes {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "The body must be 1 to 2048 bytes in unpadded base64url")
		return
	}
	err := a.sendPairingMessage(r.Context(), p.user.ID, p.device.ID, req.To, body)
	switch {
	case errors.Is(err, errCryptoInvalidRequest):
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "A device can't send a pairing message to itself")
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Active device not found")
	case errors.Is(err, errPairingMailboxFull):
		writeError(w, http.StatusTooManyRequests, "PAIRING_MAILBOX_FULL", "Too many pairing messages are waiting for that device")
	case err != nil:
		a.serverError(w, "send pairing message", err)
	default:
		w.WriteHeader(http.StatusNoContent)
	}
}

func (a *Auth) handleTakePairingMessages(w http.ResponseWriter, r *http.Request) {
	p := a.cryptoDevicePrincipal(w, r)
	if p == nil {
		return
	}
	messages, err := a.takePairingMessages(r.Context(), p.device.ID)
	if err != nil {
		a.serverError(w, "take pairing messages", err)
		return
	}
	out := make([]pairingMessageJSON, 0, len(messages))
	for _, m := range messages {
		out = append(out, pairingMessageJSON{From: m.SenderID, Body: base64.RawURLEncoding.EncodeToString(m.Body)})
	}
	writeJSON(w, http.StatusOK, map[string]any{"messages": out})
}

type envelopeSendRequest struct {
	MessageID string                 `json:"message_id"`
	ExpiresAt int64                  `json:"expires_at"`
	Envelopes []envelopeSendItemJSON `json:"envelopes"`
}

type envelopeSendItemJSON struct {
	To   string `json:"to"`
	Body string `json:"body"`
}

type envelopeJSON struct {
	ID        int64  `json:"id"`
	From      string `json:"from"`
	MessageID string `json:"message_id"`
	ExpiresAt int64  `json:"expires_at"`
	Body      string `json:"body"`
}

func (a *Auth) handleSendEnvelopes(w http.ResponseWriter, r *http.Request) {
	p := a.cryptoDevicePrincipal(w, r)
	if p == nil {
		return
	}
	var req envelopeSendRequest
	r.Body = http.MaxBytesReader(w, r.Body, envelopeRequestMaxBytes)
	decoder := json.NewDecoder(r.Body)
	if err := decoder.Decode(&req); err != nil || decoder.Decode(&struct{}{}) != io.EOF {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Send one JSON object with the message ID, expiry and envelopes")
		return
	}
	messageID, ok := decodeCanonicalBase64URL(req.MessageID)
	if !ok {
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "The message ID must be 16 bytes in unpadded base64url")
		return
	}
	items := make([]envelopeItem, 0, len(req.Envelopes))
	for _, e := range req.Envelopes {
		body, ok := decodeCanonicalBase64URL(e.Body)
		if !ok {
			writeError(w, http.StatusBadRequest, "INVALID_REQUEST", "Each envelope body must be unpadded base64url")
			return
		}
		items = append(items, envelopeItem{To: e.To, Body: body})
	}
	endpoints, err := a.sendEnvelopes(r.Context(), p.user.ID, p.device.ID, messageID, req.ExpiresAt, items)
	var recipient envelopeRecipientError
	switch {
	case errors.Is(err, errEnvelopeDuplicate):
		w.WriteHeader(http.StatusNoContent)
	case errors.Is(err, errEnvelopeInvalid):
		writeError(w, http.StatusBadRequest, "INVALID_REQUEST",
			"Send 1 to 64 envelopes of up to 32 KiB to distinct other devices, expiring within the retention period")
	case errors.Is(err, errEnvelopeConflict):
		writeError(w, http.StatusConflict, "ENVELOPE_CONFLICT", "This message ID was already used for a different send")
	case errors.Is(err, errCryptoNotReady):
		writeError(w, http.StatusConflict, "CRYPTO_NOT_READY", "This device has no registered keys")
	case errors.As(err, &recipient):
		writeError(w, http.StatusConflict, "RECIPIENT_UNAVAILABLE",
			"Device "+recipient.deviceID+" is not an active device with registered keys; nothing was stored")
	case err != nil:
		a.serverError(w, "store envelopes", err)
	default:
		a.live.notify(p.user.ID)
		a.wakeDevices(endpoints)
		w.WriteHeader(http.StatusNoContent)
	}
}

func (a *Auth) handleListEnvelopes(w http.ResponseWriter, r *http.Request) {
	p := a.cryptoDevicePrincipal(w, r)
	if p == nil {
		return
	}
	envelopes, err := a.waitingEnvelopes(r.Context(), p.device.ID)
	if err != nil {
		a.serverError(w, "list envelopes", err)
		return
	}
	out := make([]envelopeJSON, 0, len(envelopes))
	for _, e := range envelopes {
		out = append(out, envelopeJSON{
			ID: e.ID, From: e.SenderID, ExpiresAt: e.ExpiresAt,
			MessageID: base64.RawURLEncoding.EncodeToString(e.MessageID),
			Body:      base64.RawURLEncoding.EncodeToString(e.Body),
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"envelopes": out})
}

func (a *Auth) handleAckEnvelope(w http.ResponseWriter, r *http.Request) {
	p := a.cryptoDevicePrincipal(w, r)
	if p == nil {
		return
	}
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil || id <= 0 {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Envelope not found")
		return
	}
	switch err := a.ackEnvelope(r.Context(), p.device.ID, id); {
	case errors.Is(err, errNotFound):
		writeError(w, http.StatusNotFound, "NOT_FOUND", "Envelope not found")
	case err != nil:
		a.serverError(w, "acknowledge envelope", err)
	default:
		w.WriteHeader(http.StatusNoContent)
	}
}

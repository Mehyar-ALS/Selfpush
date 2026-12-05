package app

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"time"
)

const (
	defaultEnvelopeRetention = 7 * 24 * time.Hour
	envelopeMessageIDSize    = 16
	envelopeMaxBytes         = 32 << 10
	envelopeMaxRecipients    = 64
	envelopeListLimit        = 100
	// envelopeRequestMaxBytes leaves room for base64 and JSON around the largest send.
	envelopeRequestMaxBytes = 4 << 20
)

var (
	errEnvelopeInvalid   = errors.New("invalid envelope send")
	errEnvelopeConflict  = errors.New("message ID already used for a different send")
	errEnvelopeDuplicate = errors.New("send already stored")
)

// envelopeRecipientError names a recipient that is not an active device of
// the account with registered keys.
type envelopeRecipientError struct{ deviceID string }

func (e envelopeRecipientError) Error() string {
	return fmt.Sprintf("device %s can't receive encrypted envelopes", e.deviceID)
}

type envelopeItem struct {
	To   string
	Body []byte
}

type storedEnvelope struct {
	ID        int64
	SenderID  string
	MessageID []byte
	ExpiresAt int64
	Body      []byte
}

// envelopeRequestHash identifies one send: its expiry and every recipient's
// exact bytes, in recipient order. A retry with the same hash is the same send.
func envelopeRequestHash(expiresAt int64, items []envelopeItem) []byte {
	sorted := slices.Clone(items)
	slices.SortFunc(sorted, func(x, y envelopeItem) int { return strings.Compare(x.To, y.To) })
	h := sha256.New()
	binary.Write(h, binary.BigEndian, expiresAt)
	for _, item := range sorted {
		binary.Write(h, binary.BigEndian, uint32(len(item.To)))
		h.Write([]byte(item.To))
		binary.Write(h, binary.BigEndian, uint32(len(item.Body)))
		h.Write(item.Body)
	}
	return h.Sum(nil)
}

// sendEnvelopes stores one envelope for every recipient, or none. It returns
// the push endpoints of the recipients to wake. Repeating the exact same send
// returns errEnvelopeDuplicate; reusing its message ID otherwise conflicts.
func (a *Auth) sendEnvelopes(
	ctx context.Context,
	userID, senderID string,
	messageID []byte,
	expiresAt int64,
	items []envelopeItem,
) ([]string, error) {
	now := a.now()
	if len(messageID) != envelopeMessageIDSize || len(items) == 0 || len(items) > envelopeMaxRecipients ||
		expiresAt <= now.Unix() || expiresAt > now.Add(a.envelopeRetention).Unix() {
		return nil, errEnvelopeInvalid
	}
	seen := map[string]bool{}
	for _, item := range items {
		if item.To == senderID || seen[item.To] || len(item.Body) == 0 || len(item.Body) > envelopeMaxBytes {
			return nil, errEnvelopeInvalid
		}
		seen[item.To] = true
	}
	hash := envelopeRequestHash(expiresAt, items)

	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, "DELETE FROM envelope_sends WHERE sender_device_id = ? AND message_id = ? AND expires_at <= ?",
		senderID, messageID, now.Unix()); err != nil {
		return nil, err
	}
	var existing []byte
	err = tx.QueryRowContext(ctx, "SELECT request_sha256 FROM envelope_sends WHERE sender_device_id = ? AND message_id = ?",
		senderID, messageID).Scan(&existing)
	switch {
	case err == nil && bytes.Equal(existing, hash):
		return nil, errEnvelopeDuplicate
	case err == nil:
		return nil, errEnvelopeConflict
	case !errors.Is(err, sql.ErrNoRows):
		return nil, err
	}

	if _, ready, err := activeCryptoDevice(ctx, tx, userID, senderID); err != nil {
		return nil, err
	} else if !ready {
		return nil, errCryptoNotReady
	}
	var endpoints []string
	for _, item := range items {
		active, ready, err := activeCryptoDevice(ctx, tx, userID, item.To)
		if err != nil {
			return nil, err
		}
		if !active || !ready {
			return nil, envelopeRecipientError{item.To}
		}
		var endpoint string
		if err := tx.QueryRowContext(ctx, "SELECT coalesce(push_endpoint, '') FROM devices WHERE id = ?", item.To).
			Scan(&endpoint); err != nil {
			return nil, err
		}
		if endpoint != "" {
			endpoints = append(endpoints, endpoint)
		}
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO envelope_sends (sender_device_id, message_id, request_sha256, expires_at)
		VALUES (?, ?, ?, ?)`, senderID, messageID, hash, expiresAt); err != nil {
		return nil, err
	}
	for _, item := range items {
		if _, err := tx.ExecContext(ctx, `INSERT INTO envelopes
			(sender_device_id, recipient_device_id, message_id, body, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)`,
			senderID, item.To, messageID, item.Body, now.Unix(), expiresAt); err != nil {
			return nil, err
		}
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return endpoints, nil
}

// waitingEnvelopes lists unexpired envelopes for deviceID, oldest first.
func (a *Auth) waitingEnvelopes(ctx context.Context, deviceID string) ([]storedEnvelope, error) {
	rows, err := a.db.QueryContext(ctx, `SELECT id, sender_device_id, message_id, expires_at, body FROM envelopes
		WHERE recipient_device_id = ? AND expires_at > ? ORDER BY id LIMIT ?`, deviceID, a.now().Unix(), envelopeListLimit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]storedEnvelope, 0)
	for rows.Next() {
		var e storedEnvelope
		if err := rows.Scan(&e.ID, &e.SenderID, &e.MessageID, &e.ExpiresAt, &e.Body); err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	return out, rows.Err()
}

// ackEnvelope deletes an envelope once its recipient stored or rejected it.
func (a *Auth) ackEnvelope(ctx context.Context, deviceID string, id int64) error {
	result, err := a.db.ExecContext(ctx, "DELETE FROM envelopes WHERE id = ? AND recipient_device_id = ?", id, deviceID)
	if err != nil {
		return err
	}
	if n, err := result.RowsAffected(); err != nil {
		return err
	} else if n == 0 {
		return errNotFound
	}
	return nil
}

// pruneEnvelopes deletes expired envelopes, send records and pairing messages.
func (a *Auth) pruneEnvelopes(ctx context.Context) error {
	now := a.now().Unix()
	for _, query := range []string{
		"DELETE FROM envelopes WHERE expires_at <= ?",
		"DELETE FROM envelope_sends WHERE expires_at <= ?",
		"DELETE FROM pairing_messages WHERE expires_at <= ?",
	} {
		if _, err := a.db.ExecContext(ctx, query, now); err != nil {
			return err
		}
	}
	return nil
}

// cryptoWakeEndpoints returns the push endpoints of the user's active devices
// with registered keys, other than except.
func (a *Auth) cryptoWakeEndpoints(ctx context.Context, userID, except string) ([]string, error) {
	rows, err := a.db.QueryContext(ctx, `SELECT d.push_endpoint FROM devices d
		JOIN device_crypto_keys k ON k.device_id = d.id
		WHERE d.user_id = ? AND d.id != ? AND d.revoked_at IS NULL AND d.push_endpoint IS NOT NULL
		ORDER BY d.id`, userID, except)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var endpoints []string
	for rows.Next() {
		var endpoint string
		if err := rows.Scan(&endpoint); err != nil {
			return nil, err
		}
		endpoints = append(endpoints, endpoint)
	}
	return endpoints, rows.Err()
}

// wakeDevices sends each endpoint a push with no content, so the device
// syncs and fetches its envelopes. A lost wake only delays delivery until
// the device's next sync.
func (a *Auth) wakeDevices(endpoints []string) {
	for _, endpoint := range endpoints {
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), pushTimeout)
			defer cancel()
			req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, strings.NewReader("{}"))
			if err != nil {
				return
			}
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("TTL", fmt.Sprint(int(deliveryWindow.Seconds())))
			req.Header.Set("Urgency", "high")
			resp, err := a.pushClient.Do(req)
			if err != nil {
				a.logger.Warn("wake device for envelope", "error", deliveryError(0, err))
				return
			}
			resp.Body.Close()
		}()
	}
}

package app

import (
	"bytes"
	"cmp"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"slices"
	"time"
)

var errCryptoKeysRegistered = errors.New("device cryptographic keys already registered")
var errCryptoKeyInUse = errors.New("device cryptographic key already registered")
var errCryptoPublicKeysInvalid = errors.New("device cryptographic public keys are invalid")
var errCryptoNotReady = errors.New("device has no registered cryptographic keys")
var errCryptoInvalidRequest = errors.New("invalid vouch or pairing message")
var errPairingMailboxFull = errors.New("too many pairing messages waiting for the device")

const (
	pairingMessageLifetime   = 10 * time.Minute
	pairingMessageMaxBytes   = 2048
	pairingMessagesPerDevice = 8
	vouchSignatureSize       = 64
)

type cryptoVouch struct {
	VoucherID string
	Signature []byte
}

type pairingMessage struct {
	ID       int64
	SenderID string
	Body     []byte
}

type cryptoDevice struct {
	ID                  string
	Name                string
	CreatedAt           int64
	EncryptionPublicKey []byte
	SigningPublicKey    []byte
	Vouches             []cryptoVouch
}

func (a *Auth) registerCryptoKeys(
	ctx context.Context,
	userID, deviceID string,
	encryptionKey, signingKey []byte,
) error {
	if bytes.Equal(encryptionKey, signingKey) {
		return errCryptoPublicKeysInvalid
	}
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	var active bool
	if err := tx.QueryRowContext(ctx,
		"SELECT EXISTS(SELECT 1 FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL)",
		deviceID, userID,
	).Scan(&active); err != nil {
		return err
	}
	if !active {
		return errNotFound
	}
	var existingEncryptionKey, existingSigningKey []byte
	err = tx.QueryRowContext(ctx, `SELECT encryption_public_key, signing_public_key
		FROM device_crypto_keys WHERE device_id = ?`, deviceID).
		Scan(&existingEncryptionKey, &existingSigningKey)
	switch {
	case errors.Is(err, sql.ErrNoRows):
	case err != nil:
		return err
	case !bytes.Equal(existingEncryptionKey, encryptionKey) || !bytes.Equal(existingSigningKey, signingKey):
		return errCryptoKeysRegistered
	default:
		return tx.Commit()
	}

	var keyInUse bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(
		SELECT 1 FROM device_crypto_keys
		WHERE device_id <> ? AND (
			encryption_public_key IN (?, ?) OR signing_public_key IN (?, ?)
		)
	)`, deviceID, encryptionKey, signingKey, encryptionKey, signingKey).Scan(&keyInUse); err != nil {
		return err
	}
	if keyInUse {
		return errCryptoKeyInUse
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO device_crypto_keys
		(device_id, encryption_public_key, signing_public_key, created_at) VALUES (?, ?, ?, ?)`,
		deviceID, encryptionKey, signingKey, a.now().Unix())
	if err != nil {
		return err
	}
	return tx.Commit()
}

func (a *Auth) cryptoRoster(ctx context.Context, userID string) (string, []cryptoDevice, error) {
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return "", nil, err
	}
	defer tx.Rollback()

	var instanceID string
	err = tx.QueryRowContext(ctx, "SELECT value FROM settings WHERE key = 'crypto_server_instance_id'").Scan(&instanceID)
	if errors.Is(err, sql.ErrNoRows) {
		instanceID = rand.Text()
		if _, err := tx.ExecContext(ctx, `INSERT INTO settings (key, value) VALUES ('crypto_server_instance_id', ?)
			ON CONFLICT (key) DO NOTHING`, instanceID); err != nil {
			return "", nil, err
		}
		if err := tx.QueryRowContext(ctx, "SELECT value FROM settings WHERE key = 'crypto_server_instance_id'").Scan(&instanceID); err != nil {
			return "", nil, err
		}
	} else if err != nil {
		return "", nil, err
	}
	if instanceID == "" {
		return "", nil, fmt.Errorf("crypto server instance ID is empty")
	}

	rows, err := tx.QueryContext(ctx, `SELECT d.id, d.name, d.created_at,
		k.encryption_public_key, k.signing_public_key
		FROM devices d LEFT JOIN device_crypto_keys k ON k.device_id = d.id
		WHERE d.user_id = ? AND d.revoked_at IS NULL
		ORDER BY d.created_at, d.id`, userID)
	if err != nil {
		return "", nil, err
	}
	devices := make([]cryptoDevice, 0)
	for rows.Next() {
		var d cryptoDevice
		var encryptionKey, signingKey []byte
		if err := rows.Scan(&d.ID, &d.Name, &d.CreatedAt, &encryptionKey, &signingKey); err != nil {
			rows.Close()
			return "", nil, err
		}
		d.EncryptionPublicKey = encryptionKey
		d.SigningPublicKey = signingKey
		devices = append(devices, d)
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		return "", nil, err
	}
	if err := rows.Close(); err != nil {
		return "", nil, err
	}
	if err := loadVouches(ctx, tx, userID, devices); err != nil {
		return "", nil, err
	}
	if err := tx.Commit(); err != nil {
		return "", nil, err
	}
	return instanceID, devices, nil
}

func cryptoKeyID(key []byte) string {
	sum := sha256.Sum256(key)
	return hex.EncodeToString(sum[:])
}

// loadVouches attaches to each listed device the vouches from the account's
// other active devices. Revoking a device deletes its vouches, so both ends
// are active here.
func loadVouches(ctx context.Context, tx *sql.Tx, userID string, devices []cryptoDevice) error {
	index := make(map[string]int, len(devices))
	for i, d := range devices {
		index[d.ID] = i
	}
	rows, err := tx.QueryContext(ctx, `SELECT v.subject_device_id, v.voucher_device_id, v.signature
		FROM device_vouches v
		JOIN devices s ON s.id = v.subject_device_id
		JOIN devices b ON b.id = v.voucher_device_id
		WHERE s.user_id = ? AND b.user_id = s.user_id
			AND s.revoked_at IS NULL AND b.revoked_at IS NULL
		ORDER BY v.subject_device_id, v.voucher_device_id`, userID)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var subject string
		var v cryptoVouch
		if err := rows.Scan(&subject, &v.VoucherID, &v.Signature); err != nil {
			return err
		}
		if i, ok := index[subject]; ok {
			devices[i].Vouches = append(devices[i].Vouches, v)
		}
	}
	return rows.Err()
}

// activeCryptoDevice reports whether deviceID is an active device of userID,
// and whether it has registered keys.
func activeCryptoDevice(ctx context.Context, tx *sql.Tx, userID, deviceID string) (active, ready bool, err error) {
	err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM device_crypto_keys WHERE device_id = d.id)
		FROM devices d WHERE d.id = ? AND d.user_id = ? AND d.revoked_at IS NULL`, deviceID, userID).Scan(&ready)
	if errors.Is(err, sql.ErrNoRows) {
		return false, false, nil
	}
	return err == nil, ready, err
}

// storeVouch records voucherID's signed statement about subjectID. The server
// cannot check it: only devices that accepted the voucher's key can. Storing
// the same pair again replaces the signature.
func (a *Auth) storeVouch(ctx context.Context, userID, voucherID, subjectID string, signature []byte) error {
	if voucherID == subjectID || len(signature) != vouchSignatureSize {
		return errCryptoInvalidRequest
	}
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for _, id := range []string{voucherID, subjectID} {
		active, ready, err := activeCryptoDevice(ctx, tx, userID, id)
		if err != nil {
			return err
		}
		if !active {
			return errNotFound
		}
		if !ready {
			return errCryptoNotReady
		}
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO device_vouches
		(subject_device_id, voucher_device_id, signature, created_at) VALUES (?, ?, ?, ?)
		ON CONFLICT (subject_device_id, voucher_device_id) DO UPDATE SET signature = excluded.signature`,
		subjectID, voucherID, signature, a.now().Unix()); err != nil {
		return err
	}
	return tx.Commit()
}

// sendPairingMessage queues an opaque pairing message from one of the
// account's devices to another. Messages expire after a few minutes.
func (a *Auth) sendPairingMessage(ctx context.Context, userID, senderID, recipientID string, body []byte) error {
	if senderID == recipientID || len(body) == 0 || len(body) > pairingMessageMaxBytes {
		return errCryptoInvalidRequest
	}
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, "DELETE FROM pairing_messages WHERE expires_at <= ?", now.Unix()); err != nil {
		return err
	}
	active, _, err := activeCryptoDevice(ctx, tx, userID, recipientID)
	if err != nil {
		return err
	}
	if !active {
		return errNotFound
	}
	var waiting int
	if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM pairing_messages WHERE recipient_device_id = ?",
		recipientID).Scan(&waiting); err != nil {
		return err
	}
	if waiting >= pairingMessagesPerDevice {
		return errPairingMailboxFull
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO pairing_messages
		(sender_device_id, recipient_device_id, body, created_at, expires_at) VALUES (?, ?, ?, ?, ?)`,
		senderID, recipientID, body, now.Unix(), now.Add(pairingMessageLifetime).Unix()); err != nil {
		return err
	}
	return tx.Commit()
}

// takePairingMessages returns and deletes the unexpired pairing messages
// waiting for deviceID, oldest first.
func (a *Auth) takePairingMessages(ctx context.Context, deviceID string) ([]pairingMessage, error) {
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, "DELETE FROM pairing_messages WHERE expires_at <= ?", a.now().Unix()); err != nil {
		return nil, err
	}
	rows, err := tx.QueryContext(ctx, `DELETE FROM pairing_messages WHERE recipient_device_id = ?
		RETURNING id, sender_device_id, body`, deviceID)
	if err != nil {
		return nil, err
	}
	messages := make([]pairingMessage, 0)
	for rows.Next() {
		var m pairingMessage
		if err := rows.Scan(&m.ID, &m.SenderID, &m.Body); err != nil {
			rows.Close()
			return nil, err
		}
		messages = append(messages, m)
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		return nil, err
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	slices.SortFunc(messages, func(x, y pairingMessage) int { return cmp.Compare(x.ID, y.ID) })
	return messages, nil
}

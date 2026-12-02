package app

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
)

var errCryptoKeysRegistered = errors.New("device cryptographic keys already registered")
var errCryptoKeyInUse = errors.New("device cryptographic key already registered")
var errCryptoPublicKeysInvalid = errors.New("device cryptographic public keys are invalid")
var errCryptoAccountScope = errors.New("encrypted device sharing requires one enabled account")

type cryptoDevice struct {
	ID                  string
	Name                string
	CreatedAt           int64
	EncryptionPublicKey []byte
	SigningPublicKey    []byte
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

	var enabledAccounts int
	if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM users WHERE disabled_at IS NULL").Scan(&enabledAccounts); err != nil {
		return err
	}
	if enabledAccounts != 1 {
		return errCryptoAccountScope
	}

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

	var enabledAccounts int
	if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM users WHERE disabled_at IS NULL").Scan(&enabledAccounts); err != nil {
		return "", nil, err
	}
	if enabledAccounts != 1 {
		return "", nil, errCryptoAccountScope
	}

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
	if err := tx.Commit(); err != nil {
		return "", nil, err
	}
	return instanceID, devices, nil
}

func cryptoKeyID(key []byte) string {
	sum := sha256.Sum256(key)
	return hex.EncodeToString(sum[:])
}

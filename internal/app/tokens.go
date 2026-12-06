package app

import (
	"context"
	"crypto/rand"
	"database/sql"
	"errors"
	"strings"
	"time"
)

const (
	// automationTokenPrefix tells automation tokens from device tokens, so
	// one is never looked up as the other.
	automationTokenPrefix = "spa_"
	maxAutomationTokens   = 20
	tokenTouchInterval    = time.Hour
)

var errTooManyTokens = errors.New("too many automation tokens")

// AutomationToken lets a script send notes, links and files to the user's devices.
// It cannot read anything: not pushes, devices, files, nor encrypted messages.
type AutomationToken struct {
	ID         string
	Name       string
	CreatedAt  time.Time
	LastUsedAt time.Time
}

func isAutomationToken(token string) bool { return strings.HasPrefix(token, automationTokenPrefix) }

// createAutomationToken returns the token's secret; only its hash is stored.
func (a *Auth) createAutomationToken(ctx context.Context, userID, name string) (AutomationToken, string, error) {
	now := a.now()
	t := AutomationToken{ID: rand.Text(), Name: name, CreatedAt: time.Unix(now.Unix(), 0)}
	secret := automationTokenPrefix + rand.Text()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return AutomationToken{}, "", err
	}
	defer tx.Rollback()
	var count int
	if err := tx.QueryRowContext(ctx, "SELECT count(*) FROM automation_tokens WHERE user_id = ?", userID).Scan(&count); err != nil {
		return AutomationToken{}, "", err
	}
	if count >= maxAutomationTokens {
		return AutomationToken{}, "", errTooManyTokens
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO automation_tokens (id, user_id, name, token_hash, created_at)
		VALUES (?, ?, ?, ?, ?)`, t.ID, userID, name, hashSecret(secret), now.Unix()); err != nil {
		return AutomationToken{}, "", err
	}
	return t, secret, tx.Commit()
}

func (a *Auth) listAutomationTokens(ctx context.Context, userID string) ([]AutomationToken, error) {
	rows, err := a.db.QueryContext(ctx, `SELECT id, name, created_at, coalesce(last_used_at, 0)
		FROM automation_tokens WHERE user_id = ? ORDER BY created_at, id`, userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var tokens []AutomationToken
	for rows.Next() {
		var t AutomationToken
		var created, used int64
		if err := rows.Scan(&t.ID, &t.Name, &created, &used); err != nil {
			return nil, err
		}
		t.CreatedAt = time.Unix(created, 0)
		if used > 0 {
			t.LastUsedAt = time.Unix(used, 0)
		}
		tokens = append(tokens, t)
	}
	return tokens, rows.Err()
}

// revokeAutomationToken deletes the token; pushes it sent keep its name.
func (a *Auth) revokeAutomationToken(ctx context.Context, userID, id string) error {
	res, err := a.db.ExecContext(ctx, "DELETE FROM automation_tokens WHERE id = ? AND user_id = ?", id, userID)
	if err != nil {
		return err
	}
	if n, err := res.RowsAffected(); err != nil || n == 0 {
		if err == nil {
			err = errNotFound
		}
		return err
	}
	return nil
}

// automationForToken returns the token and its user, or nil when the token
// is unknown. A disabled account's tokens work again once it is enabled.
func (a *Auth) automationForToken(ctx context.Context, secret string) (*AutomationToken, *User, error) {
	var t AutomationToken
	var u User
	var created, used int64
	var disabled sql.NullInt64
	if len(secret) > maxSecretLen {
		return nil, nil, nil
	}
	err := a.db.QueryRowContext(ctx, `SELECT t.id, t.name, t.created_at, coalesce(t.last_used_at, 0),
		u.id, u.username, u.is_admin, u.disabled_at
		FROM automation_tokens t JOIN users u ON u.id = t.user_id WHERE t.token_hash = ?`, hashSecret(secret)).
		Scan(&t.ID, &t.Name, &created, &used, &u.ID, &u.Username, &u.IsAdmin, &disabled)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil, nil
	}
	if err != nil {
		return nil, nil, err
	}
	if disabled.Valid {
		return nil, nil, errAccountDisabled
	}
	now := a.now()
	t.CreatedAt, t.LastUsedAt = time.Unix(created, 0), time.Unix(used, 0)
	if now.Sub(t.LastUsedAt) >= tokenTouchInterval {
		if _, err := a.db.ExecContext(ctx, "UPDATE automation_tokens SET last_used_at = ? WHERE id = ?", now.Unix(), t.ID); err != nil {
			return nil, nil, err
		}
		t.LastUsedAt = time.Unix(now.Unix(), 0)
	}
	return &t, &u, nil
}

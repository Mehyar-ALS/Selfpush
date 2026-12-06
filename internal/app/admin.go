package app

import (
	"context"
	"crypto/rand"
	"database/sql"
	"errors"
	"fmt"
	"time"
)

const (
	// A password invite claims an empty account the administrator just
	// created. A link invite can attach a provider identity to an account
	// that already holds data, so it is short-lived.
	passwordInviteLifetime = 24 * time.Hour
	linkInviteLifetime     = time.Hour
	inviteRetention        = 30 * 24 * time.Hour
	auditRetention         = 400 * 24 * time.Hour
	auditPageSize          = 100
	inviteKindPassword     = "password"
	inviteKindLink         = "link"
)

var (
	errSelfAction      = errors.New("administrators cannot do this to their own account")
	errUsernameTaken   = errors.New("username already taken")
	errAccountNotEmpty = errors.New("account has pushes or devices")
	errAccountClaimed  = errors.New("account already has a password, identity, or data")
	errAlreadyLinked   = errors.New("account already linked")
	errInviteInvalid   = errors.New("invite not recognized, expired, cancelled, or used")
	errIdentityTaken   = errors.New("identity linked to another account")
)

// actor is whoever caused an audited change: an administrator, the account
// owner, or the operator.
type actor struct {
	id, name, remote string
}

// Account is one user as administrators see it.
type Account struct {
	ID, Username  string
	IsAdmin       bool
	HasPassword   bool
	CreatedAt     time.Time
	DisabledAt    time.Time
	Identities    int
	ActiveDevices int
	Sessions      int
	Pushes        int
}

type Identity struct {
	Issuer, Subject        string
	CreatedAt, LastLoginAt time.Time
}

type Invite struct {
	ID, Kind             string
	CreatedAt, ExpiresAt time.Time
}

type AuditEntry struct {
	At                                    time.Time
	Actor, Action, Target, Detail, Remote string
}

// audit records a change in the same transaction that makes it, and prunes
// entries past the retention period.
func (a *Auth) audit(ctx context.Context, tx execer, who actor, action, targetID, targetName, detail string) error {
	now := a.now()
	if _, err := tx.ExecContext(ctx, "DELETE FROM audit_log WHERE at <= ?", now.Add(-auditRetention).Unix()); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `INSERT INTO audit_log (at, actor_id, actor_name, action, target_id, target_name, detail, remote)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?)`, now.Unix(), who.id, who.name, action, targetID, targetName, detail, who.remote)
	if err == nil {
		a.logger.Info("audit", "action", action, "actor", who.name, "target", targetName, "detail", detail, "remote", who.remote)
	}
	return err
}

func (a *Auth) auditEntries(ctx context.Context, targetID string, limit int) ([]AuditEntry, error) {
	cond, args := "", []any{}
	if targetID != "" {
		cond, args = "WHERE target_id = ?", append(args, targetID)
	}
	rows, err := a.db.QueryContext(ctx, `SELECT at, actor_name, action, target_name, detail, remote
		FROM audit_log `+cond+` ORDER BY seq DESC LIMIT ?`, append(args, limit)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []AuditEntry
	for rows.Next() {
		var e AuditEntry
		var at int64
		if err := rows.Scan(&at, &e.Actor, &e.Action, &e.Target, &e.Detail, &e.Remote); err != nil {
			return nil, err
		}
		e.At = time.Unix(at, 0).UTC()
		out = append(out, e)
	}
	return out, rows.Err()
}

const accountColumns = `u.id, u.username, u.is_admin, u.password_hash != '', u.created_at, coalesce(u.disabled_at, 0),
	(SELECT COUNT(*) FROM identities i WHERE i.user_id = u.id),
	(SELECT COUNT(*) FROM devices d WHERE d.user_id = u.id AND d.revoked_at IS NULL),
	(SELECT COUNT(*) FROM sessions s WHERE s.user_id = u.id AND s.expires_at > ? AND s.last_seen_at > ?),
	(SELECT COUNT(*) FROM pushes p WHERE p.user_id = u.id AND p.deleted_at IS NULL)`

func (a *Auth) scanAccount(row interface{ Scan(...any) error }) (Account, error) {
	var acct Account
	var created, disabled int64
	err := row.Scan(&acct.ID, &acct.Username, &acct.IsAdmin, &acct.HasPassword, &created, &disabled,
		&acct.Identities, &acct.ActiveDevices, &acct.Sessions, &acct.Pushes)
	acct.CreatedAt = time.Unix(created, 0).UTC()
	if disabled != 0 {
		acct.DisabledAt = time.Unix(disabled, 0).UTC()
	}
	return acct, err
}

func (a *Auth) sessionWindow() []any {
	now := a.now()
	return []any{now.Unix(), now.Add(-sessionIdleTimeout).Unix()}
}

func (a *Auth) listAccounts(ctx context.Context) ([]Account, error) {
	rows, err := a.db.QueryContext(ctx, "SELECT "+accountColumns+" FROM users u ORDER BY u.username", a.sessionWindow()...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Account
	for rows.Next() {
		acct, err := a.scanAccount(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, acct)
	}
	return out, rows.Err()
}

func (a *Auth) getAccount(ctx context.Context, q querier, id string) (Account, error) {
	acct, err := a.scanAccount(q.QueryRowContext(ctx, "SELECT "+accountColumns+" FROM users u WHERE u.id = ?",
		append(a.sessionWindow(), id)...))
	if errors.Is(err, sql.ErrNoRows) {
		return Account{}, errNotFound
	}
	return acct, err
}

func (a *Auth) accountIdentities(ctx context.Context, userID string) ([]Identity, error) {
	rows, err := a.db.QueryContext(ctx, `SELECT issuer, subject, created_at, coalesce(last_login_at, 0)
		FROM identities WHERE user_id = ? ORDER BY issuer`, userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Identity
	for rows.Next() {
		var id Identity
		var created, last int64
		if err := rows.Scan(&id.Issuer, &id.Subject, &created, &last); err != nil {
			return nil, err
		}
		id.CreatedAt = time.Unix(created, 0).UTC()
		if last != 0 {
			id.LastLoginAt = time.Unix(last, 0).UTC()
		}
		out = append(out, id)
	}
	return out, rows.Err()
}

func (a *Auth) pendingInvites(ctx context.Context, userID string) ([]Invite, error) {
	rows, err := a.db.QueryContext(ctx, `SELECT id, kind, created_at, expires_at FROM invites
		WHERE user_id = ? AND used_at IS NULL AND cancelled_at IS NULL AND expires_at > ? ORDER BY created_at`,
		userID, a.now().Unix())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Invite
	for rows.Next() {
		var inv Invite
		var created, expires int64
		if err := rows.Scan(&inv.ID, &inv.Kind, &created, &expires); err != nil {
			return nil, err
		}
		inv.CreatedAt, inv.ExpiresAt = time.Unix(created, 0).UTC(), time.Unix(expires, 0).UTC()
		out = append(out, inv)
	}
	return out, rows.Err()
}

// adminTx runs change for the target account in a transaction. It loads the
// account first, so change can check its state, and rejects administrators
// acting on themselves when self is false.
func (a *Auth) adminTx(ctx context.Context, who actor, targetID string, self bool,
	change func(tx *sql.Tx, acct Account) error) (Account, error) {
	if !self && who.id == targetID {
		return Account{}, errSelfAction
	}
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return Account{}, err
	}
	defer tx.Rollback()
	acct, err := a.getAccount(ctx, tx, targetID)
	if err != nil {
		return Account{}, err
	}
	if err := change(tx, acct); err != nil {
		return Account{}, err
	}
	return acct, tx.Commit()
}

// createInvite replaces the account's pending invites of the same kind and
// returns the new invite's code, shown once.
func (a *Auth) createInvite(ctx context.Context, tx *sql.Tx, who actor, acct Account, kind string) (Invite, string, error) {
	now := a.now()
	lifetime := passwordInviteLifetime
	if kind == inviteKindLink {
		lifetime = linkInviteLifetime
	}
	code, grouped := newCode()
	inv := Invite{ID: rand.Text(), Kind: kind, CreatedAt: now, ExpiresAt: now.Add(lifetime)}
	steps := []struct {
		query string
		args  []any
	}{
		{"DELETE FROM invites WHERE expires_at <= ?", []any{now.Add(-inviteRetention).Unix()}},
		{`UPDATE invites SET cancelled_at = ? WHERE user_id = ? AND kind = ?
			AND used_at IS NULL AND cancelled_at IS NULL AND expires_at > ?`, []any{now.Unix(), acct.ID, kind, now.Unix()}},
		{`INSERT INTO invites (id, kind, user_id, code_hash, created_by, created_at, expires_at)
			VALUES (?, ?, ?, ?, ?, ?, ?)`, []any{inv.ID, kind, acct.ID, hashSecret(code), who.id, now.Unix(), inv.ExpiresAt.Unix()}},
	}
	for _, s := range steps {
		if _, err := tx.ExecContext(ctx, s.query, s.args...); err != nil {
			return Invite{}, "", err
		}
	}
	return inv, grouped, a.audit(ctx, tx, who, "invite."+kind+".create", acct.ID, acct.Username,
		"expires "+inv.ExpiresAt.Format(displayTime))
}

// createLocalAccount adds an ordinary account without a password and returns
// a password invite for it. Only local login mode has password accounts.
func (a *Auth) createLocalAccount(ctx context.Context, who actor, username string) (Account, Invite, string, error) {
	now := a.now().Unix()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return Account{}, Invite{}, "", err
	}
	defer tx.Rollback()
	var taken bool
	if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM users WHERE username = ?)", username).Scan(&taken); err != nil {
		return Account{}, Invite{}, "", err
	}
	if taken {
		return Account{}, Invite{}, "", errUsernameTaken
	}
	acct := Account{ID: rand.Text(), Username: username, CreatedAt: time.Unix(now, 0).UTC()}
	if _, err := tx.ExecContext(ctx, `INSERT INTO users (id, username, password_hash, is_admin, created_at, updated_at)
		VALUES (?, ?, '', 0, ?, ?)`, acct.ID, username, now, now); err != nil {
		return Account{}, Invite{}, "", err
	}
	if err := a.audit(ctx, tx, who, "account.create", acct.ID, username, "local account"); err != nil {
		return Account{}, Invite{}, "", err
	}
	inv, code, err := a.createInvite(ctx, tx, who, acct, inviteKindPassword)
	if err != nil {
		return Account{}, Invite{}, "", err
	}
	return acct, inv, code, tx.Commit()
}

// issuePasswordInvite gives an unclaimed account a new password invite. An
// account someone already uses is never given one: that would let an
// administrator take it over. Forgotten passwords use the operator reset.
func (a *Auth) issuePasswordInvite(ctx context.Context, who actor, targetID string) (Account, Invite, string, error) {
	var inv Invite
	var code string
	acct, err := a.adminTx(ctx, who, targetID, false, func(tx *sql.Tx, acct Account) error {
		if acct.HasPassword || acct.Identities > 0 || acct.Pushes > 0 || acct.ActiveDevices > 0 || acct.IsAdmin {
			return errAccountClaimed
		}
		if !acct.DisabledAt.IsZero() {
			return errAccountDisabled
		}
		var err error
		inv, code, err = a.createInvite(ctx, tx, who, acct, inviteKindPassword)
		return err
	})
	return acct, inv, code, err
}

// issueLinkInvite lets the owner of a provider identity attach it to an
// account that has none. The owner proves the identity by signing in.
func (a *Auth) issueLinkInvite(ctx context.Context, who actor, targetID string) (Account, Invite, string, error) {
	var inv Invite
	var code string
	acct, err := a.adminTx(ctx, who, targetID, true, func(tx *sql.Tx, acct Account) error {
		if acct.Identities > 0 {
			return errAlreadyLinked
		}
		if !acct.DisabledAt.IsZero() {
			return errAccountDisabled
		}
		var err error
		inv, code, err = a.createInvite(ctx, tx, who, acct, inviteKindLink)
		return err
	})
	return acct, inv, code, err
}

func (a *Auth) cancelInvite(ctx context.Context, who actor, targetID, inviteID string) error {
	_, err := a.adminTx(ctx, who, targetID, true, func(tx *sql.Tx, acct Account) error {
		var kind string
		err := tx.QueryRowContext(ctx, `UPDATE invites SET cancelled_at = ? WHERE id = ? AND user_id = ?
			AND used_at IS NULL AND cancelled_at IS NULL RETURNING kind`, a.now().Unix(), inviteID, acct.ID).Scan(&kind)
		if errors.Is(err, sql.ErrNoRows) {
			return errNotFound
		}
		if err != nil {
			return err
		}
		return a.audit(ctx, tx, who, "invite."+kind+".cancel", acct.ID, acct.Username, "")
	})
	return err
}

// findInvite returns the valid invite of kind for code and its account's
// username. It does not consume the invite.
func (a *Auth) findInvite(ctx context.Context, q querier, kind, code string) (Invite, string, string, error) {
	code = normalizeCode(code)
	if code == "" || len(code) > maxSecretLen {
		return Invite{}, "", "", errInviteInvalid
	}
	var inv Invite
	var userID, username string
	var created, expires int64
	err := q.QueryRowContext(ctx, `SELECT i.id, i.kind, i.created_at, i.expires_at, u.id, u.username
		FROM invites i JOIN users u ON u.id = i.user_id
		WHERE i.code_hash = ? AND i.kind = ? AND i.used_at IS NULL AND i.cancelled_at IS NULL AND i.expires_at > ?
		AND u.disabled_at IS NULL`, hashSecret(code), kind, a.now().Unix()).
		Scan(&inv.ID, &inv.Kind, &created, &expires, &userID, &username)
	if errors.Is(err, sql.ErrNoRows) {
		return Invite{}, "", "", errInviteInvalid
	}
	inv.CreatedAt, inv.ExpiresAt = time.Unix(created, 0).UTC(), time.Unix(expires, 0).UTC()
	return inv, userID, username, err
}

// useInvite marks a still-valid invite used inside tx.
func (a *Auth) useInvite(ctx context.Context, tx *sql.Tx, inviteID, kind string) (string, error) {
	now := a.now().Unix()
	var userID string
	err := tx.QueryRowContext(ctx, `UPDATE invites SET used_at = ?
		WHERE id = ? AND kind = ? AND used_at IS NULL AND cancelled_at IS NULL AND expires_at > ?
		AND user_id IN (SELECT id FROM users WHERE disabled_at IS NULL)
		RETURNING user_id`, now, inviteID, kind, now).Scan(&userID)
	if errors.Is(err, sql.ErrNoRows) {
		return "", errInviteInvalid
	}
	return userID, err
}

// linkInvitedIdentity consumes a link invite and attaches the verified
// identity to its account. It never creates an account or a session. If the
// identity already belongs to another account, nothing changes.
func (a *Auth) linkInvitedIdentity(ctx context.Context, inviteID, issuer, subject, remote string) (string, error) {
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	userID, err := a.useInvite(ctx, tx, inviteID, inviteKindLink)
	if err != nil {
		return "", err
	}
	var username, owner string
	if err := tx.QueryRowContext(ctx, "SELECT username FROM users WHERE id = ?", userID).Scan(&username); err != nil {
		return "", err
	}
	err = tx.QueryRowContext(ctx, "SELECT user_id FROM identities WHERE issuer = ? AND subject = ?", issuer, subject).Scan(&owner)
	switch {
	case err == nil && owner == userID:
		return username, tx.Commit()
	case err == nil:
		var other string
		if err := tx.QueryRowContext(ctx, "SELECT username FROM users WHERE id = ?", owner).Scan(&other); err != nil {
			return "", err
		}
		return other, errIdentityTaken
	case !errors.Is(err, sql.ErrNoRows):
		return "", err
	}
	var linked bool
	if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM identities WHERE user_id = ? AND issuer = ?)", userID, issuer).Scan(&linked); err != nil {
		return "", err
	}
	if linked {
		return username, errAlreadyLinked
	}
	if _, err := tx.ExecContext(ctx, "INSERT INTO identities (issuer, subject, user_id, created_at) VALUES (?, ?, ?, ?)",
		issuer, subject, userID, a.now().Unix()); err != nil {
		return "", err
	}
	var invitedBy string
	if err := tx.QueryRowContext(ctx, `SELECT coalesce(u.username, 'a removed account') FROM invites i
		LEFT JOIN users u ON u.id = i.created_by WHERE i.id = ?`, inviteID).Scan(&invitedBy); err != nil {
		return "", err
	}
	if err := a.audit(ctx, tx, actor{id: userID, name: username, remote: remote}, "identity.link", userID, username,
		"invite from "+invitedBy); err != nil {
		return "", err
	}
	return username, tx.Commit()
}

// setDisabled disables or enables an account. Disabling ends its sessions
// and live streams, cancels its pending keys and invites, and blocks its
// device credentials until the account is enabled again.
func (a *Auth) setDisabled(ctx context.Context, who actor, targetID string, disable bool) error {
	now := a.now().Unix()
	_, err := a.adminTx(ctx, who, targetID, false, func(tx *sql.Tx, acct Account) error {
		if disable == !acct.DisabledAt.IsZero() {
			return nil
		}
		if !disable {
			if _, err := tx.ExecContext(ctx, "UPDATE users SET disabled_at = NULL, updated_at = ? WHERE id = ?", now, acct.ID); err != nil {
				return err
			}
			return a.audit(ctx, tx, who, "account.enable", acct.ID, acct.Username, "")
		}
		steps := []struct {
			query string
			args  []any
		}{
			{"UPDATE users SET disabled_at = ?, updated_at = ? WHERE id = ?", []any{now, now, acct.ID}},
			{"DELETE FROM sessions WHERE user_id = ?", []any{acct.ID}},
			{`UPDATE enrollments SET cancelled_at = ?
				WHERE user_id = ? AND consumed_at IS NULL AND cancelled_at IS NULL`, []any{now, acct.ID}},
			{`UPDATE invites SET cancelled_at = ?
				WHERE user_id = ? AND used_at IS NULL AND cancelled_at IS NULL`, []any{now, acct.ID}},
			// Pending encrypted envelopes are cancelled, not restored on re-enable.
			{`DELETE FROM envelopes WHERE recipient_device_id IN (SELECT id FROM devices WHERE user_id = ?)`, []any{acct.ID}},
			{`DELETE FROM pairing_messages WHERE recipient_device_id IN (SELECT id FROM devices WHERE user_id = ?)`, []any{acct.ID}},
		}
		for _, s := range steps {
			if _, err := tx.ExecContext(ctx, s.query, s.args...); err != nil {
				return err
			}
		}
		return a.audit(ctx, tx, who, "account.disable", acct.ID, acct.Username,
			fmt.Sprintf("ended %d sessions; %d devices blocked", acct.Sessions, acct.ActiveDevices))
	})
	if err == nil && disable {
		a.live.closeUser(targetID, true)
	}
	return err
}

// revokeSessions signs the account out everywhere. Devices are unaffected.
func (a *Auth) revokeSessions(ctx context.Context, who actor, targetID string) error {
	_, err := a.adminTx(ctx, who, targetID, false, func(tx *sql.Tx, acct Account) error {
		res, err := tx.ExecContext(ctx, "DELETE FROM sessions WHERE user_id = ?", acct.ID)
		if err != nil {
			return err
		}
		n, err := res.RowsAffected()
		if err != nil {
			return err
		}
		return a.audit(ctx, tx, who, "account.sessions.revoke", acct.ID, acct.Username, fmt.Sprintf("%d sessions", n))
	})
	if err == nil {
		a.live.closeUser(targetID, false)
	}
	return err
}

// adminRevokeDevices revokes one device of the account, or all of them when
// deviceID is empty.
func (a *Auth) adminRevokeDevices(ctx context.Context, who actor, targetID, deviceID string) error {
	var ids []string
	var cancelled bool
	_, err := a.adminTx(ctx, who, targetID, true, func(tx *sql.Tx, acct Account) error {
		var name string
		if deviceID != "" {
			err := tx.QueryRowContext(ctx, "SELECT name FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL",
				deviceID, acct.ID).Scan(&name)
			if errors.Is(err, sql.ErrNoRows) {
				return errNotFound
			}
			if err != nil {
				return err
			}
		}
		var err error
		if ids, cancelled, err = a.revokeDevicesTx(ctx, tx, acct.ID, deviceID); err != nil {
			return err
		}
		if deviceID != "" {
			return a.audit(ctx, tx, who, "device.revoke", acct.ID, acct.Username, name)
		}
		return a.audit(ctx, tx, who, "account.devices.revoke", acct.ID, acct.Username, fmt.Sprintf("%d devices", len(ids)))
	})
	if err == nil {
		a.afterRevoke(targetID, ids, cancelled)
	}
	return err
}

// unlinkIdentities removes the account's provider identities. In OIDC mode
// that also ends its sessions, since it can no longer sign in; administrators
// cannot unlink themselves there.
func (a *Auth) unlinkIdentities(ctx context.Context, who actor, targetID string) error {
	oidcMode := a.mode == LoginOIDC
	_, err := a.adminTx(ctx, who, targetID, !oidcMode, func(tx *sql.Tx, acct Account) error {
		if acct.Identities == 0 {
			return errNotFound
		}
		if _, err := tx.ExecContext(ctx, "DELETE FROM identities WHERE user_id = ?", acct.ID); err != nil {
			return err
		}
		detail := ""
		if oidcMode {
			if _, err := tx.ExecContext(ctx, "DELETE FROM sessions WHERE user_id = ?", acct.ID); err != nil {
				return err
			}
			detail = "sessions ended"
		}
		return a.audit(ctx, tx, who, "identity.unlink", acct.ID, acct.Username, detail)
	})
	if err == nil && oidcMode {
		a.live.closeUser(targetID, false)
	}
	return err
}

// deleteAccount removes an account that never held data, such as one created
// by signing in before an identity was linked. Accounts with pushes or
// devices, even revoked ones, are kept; there is no account merging.
func (a *Auth) deleteAccount(ctx context.Context, who actor, targetID string) error {
	_, err := a.adminTx(ctx, who, targetID, false, func(tx *sql.Tx, acct Account) error {
		var devices int
		if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM devices WHERE user_id = ?", acct.ID).Scan(&devices); err != nil {
			return err
		}
		if devices > 0 || acct.Pushes > 0 {
			return errAccountNotEmpty
		}
		if _, err := tx.ExecContext(ctx, "DELETE FROM users WHERE id = ?", acct.ID); err != nil {
			return err
		}
		return a.audit(ctx, tx, who, "account.delete", acct.ID, acct.Username, "")
	})
	if err == nil {
		a.live.closeUser(targetID, true)
	}
	return err
}

// operator is the actor for changes made with a setup code from the server log.
func operator(remote string) actor {
	return actor{id: "", name: "operator", remote: remote}
}

package app

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/rand/v2"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	outboxBatch       = 16
	outboxConcurrency = 4
	outboxLease       = time.Minute
	outboxIdle        = time.Minute
	outboxPrune       = time.Hour
	retryBase         = 30 * time.Second
	retryMax          = time.Hour
	// deliveryWindow matches the hint TTL: after it the push service would
	// drop the hint anyway, so the recipient is marked failed.
	deliveryWindow    = 24 * time.Hour
	pushTimeout       = 10 * time.Second
	maxEndpointLen    = 2048
	maxPushRespBody   = 64 << 10
	errEndpointGone   = "push endpoint no longer exists"
	errEndpointDenied = "push endpoint address is not allowed"
)

var errBlockedAddress = errors.New("destination address is not allowed")

// blockedPrefixes are special-purpose ranges that net/netip does not already
// classify as private, loopback, link-local, multicast, or unspecified.
var blockedPrefixes = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"),
	netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("64:ff9b::/96"),
	netip.MustParsePrefix("64:ff9b:1::/48"),
	netip.MustParsePrefix("2001::/32"),
	netip.MustParsePrefix("2001:db8::/32"),
	netip.MustParsePrefix("2002::/16"),
}

// publicAddr reports whether addr is a globally routable unicast address.
func publicAddr(addr netip.Addr) bool {
	addr = addr.Unmap()
	if !addr.IsGlobalUnicast() || addr.IsPrivate() {
		return false
	}
	for _, p := range blockedPrefixes {
		if p.Contains(addr) {
			return false
		}
	}
	return true
}

// guardDial rejects connections to non-public addresses after DNS
// resolution, so a hostname cannot be pointed at the server's own network.
func guardDial(_, address string, _ syscall.RawConn) error {
	ap, err := netip.ParseAddrPort(address)
	if err != nil || !publicAddr(ap.Addr()) {
		return errBlockedAddress
	}
	return nil
}

func newPushClient(allowPrivate bool) *http.Client {
	dialer := &net.Dialer{Timeout: pushTimeout, KeepAlive: 30 * time.Second}
	if !allowPrivate {
		dialer.Control = guardDial
	}
	return &http.Client{
		Timeout: pushTimeout,
		Transport: &http.Transport{
			Proxy:                 nil,
			DialContext:           dialer.DialContext,
			ForceAttemptHTTP2:     true,
			MaxIdleConns:          16,
			IdleConnTimeout:       90 * time.Second,
			TLSHandshakeTimeout:   pushTimeout,
			ResponseHeaderTimeout: pushTimeout,
		},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
}

// pushEndpointProblem validates a UnifiedPush endpoint URL and returns a
// problem for the client, or "".
func pushEndpointProblem(raw string, allowPrivate bool) string {
	if raw == "" || len(raw) > maxEndpointLen {
		return "The push endpoint must be a URL of at most 2048 characters."
	}
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" || u.Hostname() == "" || u.User != nil || u.Fragment != "" || u.Opaque != "" {
		return "The push endpoint must be an absolute URL without credentials or fragment."
	}
	if u.Scheme != "https" && !(allowPrivate && u.Scheme == "http") {
		return "The push endpoint must use HTTPS."
	}
	if allowPrivate {
		return ""
	}
	host := strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))
	if host == "localhost" || strings.HasSuffix(host, ".localhost") {
		return "The push endpoint must be on a public network address."
	}
	if addr, err := netip.ParseAddr(host); err == nil && !publicAddr(addr) {
		return "The push endpoint must be on a public network address."
	}
	return ""
}

func (a *Auth) wakeOutbox() {
	select {
	case a.outboxWake <- struct{}{}:
	default:
	}
}

// RunOutbox delivers queued push hints until ctx is cancelled. Delivery is
// at least once: a crash after sending but before recording sends again, and
// devices deduplicate by push ID.
func (a *Auth) RunOutbox(ctx context.Context) {
	var lastPrune time.Time
	for {
		if now := a.now(); now.Sub(lastPrune) >= outboxPrune {
			if err := a.pruneInbox(ctx); err != nil && ctx.Err() == nil {
				a.logger.Error("prune inbox", "error", err)
			}
			if err := a.pruneUploads(ctx); err != nil && ctx.Err() == nil {
				a.logger.Error("prune uploads", "error", err)
			}
			if err := a.pruneEnvelopes(ctx); err != nil && ctx.Err() == nil {
				a.logger.Error("prune envelopes", "error", err)
			}
			lastPrune = now
		}
		wait, err := a.deliverDue(ctx)
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			a.logger.Error("deliver push hints", "error", err)
			wait = 30 * time.Second
		}
		timer := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-a.outboxWake:
		case <-timer.C:
		}
		timer.Stop()
	}
}

type delivery struct {
	pushID, deviceID, userID, endpoint string
	attempts                           int
	created                            time.Time
}

// deliverDue sends every due hint and returns how long to wait before the
// next one is due.
func (a *Auth) deliverDue(ctx context.Context) (time.Duration, error) {
	for {
		batch, err := a.claimDeliveries(ctx)
		if err != nil {
			return 0, err
		}
		sem := make(chan struct{}, outboxConcurrency)
		var wg sync.WaitGroup
		for _, d := range batch {
			sem <- struct{}{}
			wg.Go(func() {
				defer func() { <-sem }()
				status, sendErr := a.sendHint(ctx, d)
				if ctx.Err() != nil {
					return
				}
				if err := a.recordDelivery(ctx, d, status, sendErr); err != nil {
					a.logger.Error("record push delivery", "push", d.pushID, "device", d.deviceID, "error", err)
				}
			})
		}
		wg.Wait()
		if ctx.Err() != nil {
			return 0, ctx.Err()
		}
		if len(batch) < outboxBatch {
			break
		}
	}
	var next sql.NullInt64
	if err := a.db.QueryRowContext(ctx, "SELECT min(next_attempt_at) FROM push_recipients WHERE state = 'pending'").
		Scan(&next); err != nil {
		return 0, err
	}
	if !next.Valid {
		return outboxIdle, nil
	}
	return min(max(time.Unix(next.Int64, 0).Sub(a.now()), time.Second), outboxIdle), nil
}

// claimDeliveries leases due hints so a slow send is not retried in parallel,
// and settles hints whose device was revoked or lost its endpoint.
func (a *Auth) claimDeliveries(ctx context.Context) ([]delivery, error) {
	now := a.now()
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, `SELECT r.push_id, r.device_id, p.user_id, coalesce(d.push_endpoint, ''),
		d.revoked_at IS NOT NULL, r.attempts, p.created_at
		FROM push_recipients r JOIN devices d ON d.id = r.device_id JOIN pushes p ON p.id = r.push_id
		WHERE r.state = 'pending' AND r.next_attempt_at <= ? ORDER BY r.next_attempt_at LIMIT ?`, now.Unix(), outboxBatch)
	if err != nil {
		return nil, err
	}
	type claimed struct {
		delivery
		revoked bool
	}
	var due []claimed
	for rows.Next() {
		var c claimed
		var created int64
		if err := rows.Scan(&c.pushID, &c.deviceID, &c.userID, &c.endpoint, &c.revoked, &c.attempts, &created); err != nil {
			rows.Close()
			return nil, err
		}
		c.created = time.Unix(created, 0)
		due = append(due, c)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return nil, err
	}
	var batch []delivery
	notify := map[string]bool{}
	for _, c := range due {
		var update string
		var args []any
		switch {
		case c.revoked:
			update = "state = 'cancelled', next_attempt_at = NULL"
		case c.endpoint == "":
			update = "state = 'no_endpoint', next_attempt_at = NULL"
		default:
			update, args = "next_attempt_at = ?", []any{now.Add(outboxLease).Unix()}
			batch = append(batch, c.delivery)
		}
		if _, err := tx.ExecContext(ctx, "UPDATE push_recipients SET "+update+" WHERE push_id = ? AND device_id = ?",
			append(args, c.pushID, c.deviceID)...); err != nil {
			return nil, err
		}
		if c.revoked || c.endpoint == "" {
			if err := recordEvent(ctx, tx, c.userID, eventPushUpdated, c.pushID, now); err != nil {
				return nil, err
			}
			notify[c.userID] = true
		}
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	for userID := range notify {
		a.live.notify(userID)
	}
	return batch, nil
}

// sendHint posts the push ID to the device's push service. The hint carries
// no note content; the device fetches the note with its own credential.
func (a *Auth) sendHint(ctx context.Context, d delivery) (int, error) {
	body, _ := json.Marshal(map[string]string{"push_id": d.pushID})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, d.endpoint, bytes.NewReader(body))
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("TTL", fmt.Sprint(int(deliveryWindow.Seconds())))
	req.Header.Set("Urgency", "high")
	resp, err := a.pushClient.Do(req)
	if err != nil {
		return 0, err
	}
	io.Copy(io.Discard, io.LimitReader(resp.Body, maxPushRespBody))
	resp.Body.Close()
	return resp.StatusCode, nil
}

// deliveryError describes a failed send without the endpoint URL, which is
// a capability for the device's push topic.
func deliveryError(status int, err error) string {
	switch {
	case errors.Is(err, errBlockedAddress):
		return errEndpointDenied
	case errors.Is(err, context.DeadlineExceeded) || isTimeout(err):
		return "push service timed out"
	case err != nil:
		return "push service unreachable"
	default:
		return fmt.Sprintf("push service returned HTTP %d", status)
	}
}

func isTimeout(err error) bool {
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}

func (a *Auth) recordDelivery(ctx context.Context, d delivery, status int, sendErr error) error {
	now := a.now()
	attempts := d.attempts + 1
	var update string
	var args []any
	clearEndpoint := false
	switch {
	case sendErr == nil && status >= 200 && status < 300:
		update, args = "state = 'sent', sent_at = ?, next_attempt_at = NULL, last_error = NULL", []any{now.Unix()}
	case sendErr == nil && (status == http.StatusNotFound || status == http.StatusGone):
		update, args = "state = 'failed', next_attempt_at = NULL, last_error = ?", []any{errEndpointGone}
		clearEndpoint = true
	case errors.Is(sendErr, errBlockedAddress),
		sendErr == nil && status != http.StatusTooManyRequests && status < 500:
		update, args = "state = 'failed', next_attempt_at = NULL, last_error = ?", []any{deliveryError(status, sendErr)}
	default:
		delay := min(retryBase<<min(attempts-1, 10), retryMax)
		delay += rand.N(delay / 10)
		next := now.Add(delay)
		if next.After(d.created.Add(deliveryWindow)) {
			update = "state = 'failed', next_attempt_at = NULL, last_error = ?"
			args = []any{deliveryError(status, sendErr) + "; gave up after 24 hours"}
		} else {
			update, args = "next_attempt_at = ?, last_error = ?", []any{next.Unix(), deliveryError(status, sendErr)}
		}
	}
	tx, err := a.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	res, err := tx.ExecContext(ctx, "UPDATE push_recipients SET attempts = ?, "+update+
		" WHERE push_id = ? AND device_id = ? AND state = 'pending'", append(append([]any{attempts}, args...), d.pushID, d.deviceID)...)
	if err != nil {
		return err
	}
	if n, err := res.RowsAffected(); err != nil || n == 0 {
		return err
	}
	if clearEndpoint {
		if _, err := tx.ExecContext(ctx, "UPDATE devices SET push_endpoint = NULL WHERE id = ? AND push_endpoint = ?",
			d.deviceID, d.endpoint); err != nil {
			return err
		}
	}
	if err := recordEvent(ctx, tx, d.userID, eventPushUpdated, d.pushID, now); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	if sendErr != nil || status >= 300 {
		a.logger.Warn("push hint not delivered", "push", d.pushID, "device", d.deviceID, "attempt", attempts,
			"status", status, "problem", deliveryError(status, sendErr))
	}
	a.live.notify(d.userID)
	return nil
}

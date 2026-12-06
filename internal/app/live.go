package app

import (
	"sync"
)

const maxLivePerUser = 16

// liveHub fans out change hints to open event streams. Hints carry no data:
// a client that receives one reads /api/v1/events from its cursor.
type liveHub struct {
	mu     sync.Mutex
	closed bool
	users  map[string]map[*liveSub]struct{}
}

type liveSub struct {
	userID      string
	deviceID    string
	sessionHash string
	hint        chan struct{}
	done        chan struct{}
	once        sync.Once
}

func newLiveHub() *liveHub {
	return &liveHub{users: map[string]map[*liveSub]struct{}{}}
}

func (s *liveSub) close() { s.once.Do(func() { close(s.done) }) }

// subscribe registers a stream. It returns nil when the user has too many
// open streams or the server is shutting down.
func (h *liveHub) subscribe(userID, deviceID, sessionHash string) *liveSub {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed || len(h.users[userID]) >= maxLivePerUser {
		return nil
	}
	s := &liveSub{userID: userID, deviceID: deviceID, sessionHash: sessionHash,
		hint: make(chan struct{}, 1), done: make(chan struct{})}
	if h.users[userID] == nil {
		h.users[userID] = map[*liveSub]struct{}{}
	}
	h.users[userID][s] = struct{}{}
	return s
}

func (h *liveHub) unsubscribe(s *liveSub) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if subs := h.users[s.userID]; subs != nil {
		delete(subs, s)
		if len(subs) == 0 {
			delete(h.users, s.userID)
		}
	}
	s.close()
}

// connected returns the user's devices that hold an open stream now.
func (h *liveHub) connected(userID string) map[string]bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	online := map[string]bool{}
	for s := range h.users[userID] {
		if s.deviceID != "" {
			online[s.deviceID] = true
		}
	}
	return online
}

// notify wakes every stream of the user without blocking; a pending hint
// already covers later changes.
func (h *liveHub) notify(userID string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for s := range h.users[userID] {
		select {
		case s.hint <- struct{}{}:
		default:
		}
	}
}

func (h *liveHub) closeWhere(match func(*liveSub) bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, subs := range h.users {
		for s := range subs {
			if match(s) {
				s.close()
			}
		}
	}
}

func (h *liveHub) closeDevice(deviceID string) {
	h.closeWhere(func(s *liveSub) bool { return s.deviceID == deviceID })
}

func (h *liveHub) closeSession(hash string) {
	h.closeWhere(func(s *liveSub) bool { return s.sessionHash != "" && s.sessionHash == hash })
}

// closeUser ends the user's streams: only web sessions, or devices too.
func (h *liveHub) closeUser(userID string, devices bool) {
	h.closeWhere(func(s *liveSub) bool { return s.userID == userID && (devices || s.deviceID == "") })
}

// Close ends all streams and refuses new ones, so server shutdown does not
// wait for open connections.
func (h *liveHub) Close() {
	h.mu.Lock()
	h.closed = true
	h.mu.Unlock()
	h.closeWhere(func(*liveSub) bool { return true })
}

// CloseLive ends all event streams; register it with http.Server.RegisterOnShutdown.
func (a *Auth) CloseLive() { a.live.Close() }

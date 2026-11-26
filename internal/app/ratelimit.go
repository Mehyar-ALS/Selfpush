package app

import (
	"sync"
	"time"

	"golang.org/x/time/rate"
)

// keyedLimiter is a token bucket per key with a bounded number of keys.
type keyedLimiter struct {
	mu      sync.Mutex
	limit   rate.Limit
	burst   int
	max     int
	entries map[string]*rate.Limiter
}

func newKeyedLimiter(every time.Duration, burst, max int) *keyedLimiter {
	return &keyedLimiter{limit: rate.Every(every), burst: burst, max: max, entries: map[string]*rate.Limiter{}}
}

func (l *keyedLimiter) allow(key string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	lim, ok := l.entries[key]
	if !ok {
		if len(l.entries) >= l.max {
			// A refilled bucket is equivalent to a new one, so dropping it is safe.
			for k, v := range l.entries {
				if v.TokensAt(now) >= float64(l.burst) {
					delete(l.entries, k)
				}
			}
			if len(l.entries) >= l.max {
				return false
			}
		}
		lim = rate.NewLimiter(l.limit, l.burst)
		l.entries[key] = lim
	}
	return lim.AllowN(now, 1)
}

func (l *keyedLimiter) reset(key string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.entries, key)
}

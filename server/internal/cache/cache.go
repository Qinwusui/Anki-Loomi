// Package cache provides bounded process-local TTL counters.
package cache

import (
	"context"
	"sync"
	"time"
)

type entry struct {
	until time.Time
	count int
}
type Cache struct {
	mu      sync.Mutex
	entries map[string]entry
}

// Allow limits attempts per fixed window and bounds memory under churn.
func (c *Cache) Allow(key string, n int, ttl time.Duration) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.entries == nil {
		c.entries = make(map[string]entry)
	}
	now := time.Now()
	v, ok := c.entries[key]
	if !ok && len(c.entries) >= 10000 {
		return false
	}
	if !now.Before(v.until) {
		v = entry{until: now.Add(ttl)}
	}
	if v.count >= n {
		return false
	}
	v.count++
	c.entries[key] = v
	return true
}

// Run removes expired keys until shutdown.
func (c *Cache) Run(ctx context.Context, tick func(context.Context)) {
	t := time.NewTicker(time.Minute)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-t.C:
			c.clean(now)
			tick(ctx)
		}
	}
}
func (c *Cache) clean(now time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for k, v := range c.entries {
		if !now.Before(v.until) {
			delete(c.entries, k)
		}
	}
}

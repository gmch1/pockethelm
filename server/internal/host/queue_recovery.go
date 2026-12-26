package host

import (
	"context"
	"sync"
)

// A slow operation may serialize its own conversation, never unrelated threads.
type threadLocks struct {
	mu      sync.Mutex
	entries map[string]*threadLock
}
type threadLock struct {
	gate chan struct{}
	refs int
}

func (l *threadLocks) acquire(ctx context.Context, id string) (func(), error) {
	l.mu.Lock()
	if l.entries == nil {
		l.entries = make(map[string]*threadLock)
	}
	e := l.entries[id]
	if e == nil {
		e = &threadLock{gate: make(chan struct{}, 1)}
		l.entries[id] = e
	}
	e.refs++
	l.mu.Unlock()
	release := func() {
		l.mu.Lock()
		e.refs--
		if e.refs == 0 {
			delete(l.entries, id)
		}
		l.mu.Unlock()
	}
	unlock := func() { <-e.gate; release() }
	select {
	case <-ctx.Done():
		release()
		return nil, ctx.Err()
	case e.gate <- struct{}{}:
		if ctx.Err() != nil {
			unlock()
			return nil, ctx.Err()
		}
		return unlock, nil
	}
}

type settlement struct{ id, state string }

// Retry only the database transition. A process restart converts abandoned
// claims to unknown in OpenStore, never to a fresh delivery.
func (s *Server) settlePending(ctx context.Context, t string) bool {
	if _, ok := s.settlements.Load(t); !ok {
		return true
	}
	unlock, err := s.locks.acquire(ctx, t)
	if err != nil {
		return false
	}
	defer unlock()
	raw, ok := s.settlements.Load(t)
	if !ok {
		return true
	}
	pending := raw.(settlement)
	err = finish(s.db.db, pending.id, "dispatching", pending.state)
	if err != nil && err != conflict {
		return false
	}
	s.settlements.Delete(t)
	s.queueChanged(t)
	return true
}

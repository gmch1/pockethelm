package host

import (
	"context"
	"fmt"
	"testing"
)

// The phone has paged farther back than the bounded background reconciliation.
type oldMessageEngine struct {
	*fake
	pages int
}

func (f *oldMessageEngine) Call(ctx context.Context, method string, p Object) (Object, error) {
	if method != "thread/items/list" {
		return f.fake.Call(ctx, method, p)
	}
	f.pages++
	if str(p["cursor"]) == "5" {
		return Object{"data": []any{Object{"item": Object{"type": "userMessage", "clientId": "c"}}}}, nil
	}
	return Object{"nextCursor": fmt.Sprint(f.pages), "data": []any{Object{"item": Object{"type": "agentMessage"}}}}, nil
}

func TestDismissBeyondHistoryProbeReleasesOnlyNext(t *testing.T) {
	s, f := prepare(t)
	engine := &oldMessageEngine{fake: f}
	s.engine = engine
	entry := enqueue(t, s, "c")
	if _, err := s.db.db.Exec("UPDATE inbox SET state='unknown'"); err != nil {
		t.Fatal(err)
	}
	enqueue(t, s, "later")
	f.active = false
	s.poll(t.Context(), "t", true)
	rows, err := load(s.db.db, "t")
	if err != nil || len(rows) != 2 || rows[0].state != "unknown" || len(f.inputs) != 0 {
		t.Fatal(err, rows, f.inputs)
	}
	if _, err = s.route(t.Context(), "queue.dismiss", entry); err != nil {
		t.Fatal(err)
	}
	s.poll(t.Context(), "t", false)
	if len(f.inputs) != 1 || f.inputs[0] != "later" {
		t.Fatal(f.inputs)
	}
}

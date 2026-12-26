package host

import (
	"context"
	"testing"
)

type stopEngine struct {
	*fake
	err error
}

func (f stopEngine) Call(ctx context.Context, m string, p Object) (Object, error) {
	if m == "turn/interrupt" {
		return nil, f.err
	}
	return f.fake.Call(ctx, m, p)
}
func TestInterruptQueue(t *testing.T) {
	for _, tc := range []struct {
		name  string
		err   error
		state string
	}{
		{"rejected", reject("stale turn"), "waiting"}, {"lost", errLost, "paused"}, {"accepted", nil, "paused"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, f := prepare(t)
			s.engine = stopEngine{f, tc.err}
			enqueue(t, s, "A")
			_, err := s.route(t.Context(), "turn/interrupt", Object{"threadId": "t", "turnId": "old"})
			if err != tc.err {
				t.Fatal(err)
			}
			enqueue(t, s, "B")
			enqueue(t, s, "C")
			f.active = false
			rows, e := load(s.db.db, "t")
			if e != nil || len(rows) != 3 || rows[0].state != tc.state {
				t.Fatal(rows, e)
			}
			s.poll(t.Context(), "t", false)
			if tc.state == "waiting" {
				if len(f.inputs) != 1 || f.inputs[0] != "A" {
					t.Fatal(f.inputs)
				}
			} else if len(f.inputs) != 0 {
				t.Fatal(f.inputs)
			}
		})
	}
}
func TestRestoreOnlyOriginalPause(t *testing.T) {
	s, _ := prepare(t)
	enqueue(t, s, "A")
	s.db.pauseWaiting("t")
	enqueue(t, s, "B")
	enqueue(t, s, "C")
	changed, err := s.db.pauseWaiting("t")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.db.Exec("UPDATE inbox SET rev=rev+1 WHERE client='B'"); err != nil {
		t.Fatal(err)
	}
	if err = s.db.restoreWaiting(changed); err != nil {
		t.Fatal(err)
	}
	rows, e := load(s.db.db, "t")
	if e != nil || len(rows) != 3 || rows[0].state != "paused" || rows[1].state != "paused" || rows[2].state != "waiting" {
		t.Fatal(rows, e)
	}
}

func TestBlockedQueues(t *testing.T) {
	s, _ := prepare(t)
	enqueue(t, s, "A")
	for _, state := range []string{"waiting", "paused", "unknown", "done"} {
		if _, e := s.db.db.Exec("UPDATE inbox SET state=?", state); e != nil {
			t.Fatal(e)
		}
		r, e := s.route(t.Context(), "host/blockedQueues", Object{})
		if e != nil {
			t.Fatal(e)
		}
		ids := r["threads"].([]string)
		if (len(ids) == 1 && ids[0] == "t") != (state == "paused" || state == "unknown") {
			t.Fatal(state, ids)
		}
	}
}

func TestColdQueueCanBeManagedWithoutResumingEngine(t *testing.T) {
	for _, state := range []string{"paused", "unknown"} {
		s, _ := prepare(t)
		f := &notLoadedFake{}
		s.engine = f
		payload := enqueue(t, s, "A")
		if _, err := s.db.db.Exec("UPDATE inbox SET state=?", state); err != nil {
			t.Fatal(err)
		}
		s.poll(t.Context(), "t", false)
		r, err := s.route(t.Context(), "thread/queue/list", Object{"threadId": "t"})
		if err != nil || len(array(r["data"])) != 1 || str(object(array(r["data"])[0])["hostState"]) != state || f.loaded {
			t.Fatal(r, err)
		}
		method := "queue.resume"
		if state == "unknown" {
			method = "queue.dismiss"
		}
		if _, err = s.route(t.Context(), method, payload); err != nil || f.loaded {
			t.Fatal(err)
		}
		s.poll(t.Context(), "t", false)
		if (state == "paused") != f.loaded {
			t.Fatal("unexpected engine state", state)
		}
	}
}

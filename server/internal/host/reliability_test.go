package host

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestTimelineReplyKeepsItsStreamPosition(t *testing.T) {
	a, b := net.Pipe()
	defer b.Close()
	b.SetDeadline(time.Now().Add(3 * time.Second))
	c := newPeer(a)
	defer c.close()
	// Simulate a peer whose writer has stalled. A later event arrives while
	// the history response is still being transformed.
	c.pushRawEvent([]byte("before\n"))
	ctx, reply := c.orderedReply(t.Context())
	ctx.Value(reserveKey{}).(func())()
	c.pushRawEvent([]byte("after\n"))
	go c.write()
	reply(Object{"id": 1})
	sc := bufio.NewScanner(b)
	for _, want := range []string{"before", `{"id":1}`, "after"} {
		if !sc.Scan() || sc.Text() != want {
			t.Fatalf("expected %s got %s", want, sc.Text())
		}
	}
}

func TestSlowPeerCannotBlockFastSubscriber(t *testing.T) {
	s, _ := prepare(t)
	a, b := net.Pipe()
	defer b.Close()
	slow := newPeer(a)
	defer slow.close()
	x, y := net.Pipe()
	defer y.Close()
	fast := newPeer(x)
	defer fast.close()
	s.peers[slow] = &peerState{}
	s.peers[fast] = &peerState{}
	for i := 0; i < 2000; i++ {
		s.Notify(Object{"method": "item/agentMessage/delta", "params": Object{"threadId": "t", "delta": "x"}})
		select {
		case <-fast.out:
		default:
			t.Fatal(i)
		}
	}
	select {
	case <-slow.done:
	default:
		t.Fatal("silent loss on stalled peer")
	}
}

func TestFinishRetriesOnlyPersistence(t *testing.T) {
	for _, tc := range []struct {
		name     string
		failure  error
		expected string
	}{
		{"success", nil, "done"}, {"reject", reject("busy"), "paused"}, {"unclear", errLost, "unknown"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, f := prepare(t)
			f.active = false
			f.refusal = tc.failure
			enqueue(t, s, "A")
			enqueue(t, s, "B")
			_, err := s.db.db.Exec("CREATE TRIGGER fail_finish BEFORE UPDATE ON inbox WHEN OLD.state='dispatching' BEGIN SELECT RAISE(ABORT,'transient'); END")
			if err != nil {
				t.Fatal(err)
			}
			s.poll(t.Context(), "t", false)
			s.poll(t.Context(), "t", false)
			if len(f.inputs) != 1 {
				t.Fatal(f.inputs)
			}
			if _, err = s.db.db.Exec("DROP TRIGGER fail_finish"); err != nil {
				t.Fatal(err)
			}
			f.active = true
			s.poll(t.Context(), "t", false)
			var state string
			if err = s.db.db.QueryRow("SELECT state FROM inbox WHERE client='A'").Scan(&state); err != nil || state != tc.expected {
				t.Fatal(err, state)
			}
			f.active = false
			f.refusal = nil
			for i := 0; i < 5; i++ {
				s.poll(t.Context(), "t", false)
			}
			if tc.expected == "done" {
				if len(f.inputs) != 2 || f.inputs[1] != "B" {
					t.Fatal(f.inputs)
				}
			} else if len(f.inputs) != 1 {
				t.Fatal(f.inputs)
			}
		})
	}
}

func TestExpiredStopAndIndependentThreads(t *testing.T) {
	s, _ := prepare(t)
	enqueue(t, s, "A")
	release, err := s.locks.acquire(t.Context(), "t")
	if err != nil {
		t.Fatal(err)
	}
	defer release()
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan error, 1)
	go func() {
		_, err := s.route(ctx, "turn/interrupt", Object{"threadId": "t", "turnId": "run"})
		done <- err
	}()
	cancel()
	select {
	case err := <-done:
		var r *Rejection
		if !errors.As(err, &r) {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("cancelled waiter stuck")
	}
	var wg sync.WaitGroup
	for i := 0; i < 128; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			ctx, cancel := context.WithTimeout(t.Context(), time.Second)
			defer cancel()
			release, err := s.locks.acquire(ctx, fmt.Sprint(i))
			if err != nil {
				t.Error(err)
				return
			}
			release()
		}()
	}
	wg.Wait()
	rows, err := load(s.db.db, "t")
	if err != nil || len(rows) != 1 || rows[0].state != "waiting" || rows[0].rev != 1 {
		t.Fatal(rows, err)
	}
}
func TestDocumentRetentionThroughHandoff(t *testing.T) {
	t.Setenv("XDG_CACHE_HOME", t.TempDir())
	s, f := prepare(t)
	data, err := receiveDocument(bytes.NewBufferString("abc"), mediaRequest{Path: "测试.txt", Size: 3})
	if err != nil {
		t.Fatal(err)
	}
	path := string(data)
	expire := func() {
		old := time.Now().Add(-25 * time.Hour)
		if e := os.Chtimes(path, old, old); e != nil {
			t.Fatal(e)
		}
	}
	first := enqueue(t, s, "@"+path)
	enqueue(t, s, "use\n@"+path)
	if _, err = s.route(t.Context(), "thread/queue/delete", first); err != nil {
		t.Fatal(err)
	}
	expire()
	s.db.pruneDocuments()
	if _, e := os.Stat(path); e != nil {
		t.Fatal(e)
	}
	f.active = false
	s.poll(t.Context(), "t", false)
	s.db.pruneDocuments()
	if _, e := os.Stat(path); e != nil || len(f.inputs) != 1 {
		t.Fatal(e, f.inputs)
	}
	expire()
	s.db.pruneDocuments()
	if _, e := os.Stat(path); !os.IsNotExist(e) {
		t.Fatal(e)
	}
	msg := Object{"threadId": "t", "clientUserMessageId": "missing", "input": []any{Object{"type": "text", "text": "missing @" + path}}}
	if _, e := s.db.enqueue(msg); e == nil {
		t.Fatal("accepted missing file")
	}
	if e := os.WriteFile(path, []byte("abc"), 0600); e != nil {
		t.Fatal(e)
	}
	if _, e := s.db.enqueue(msg); e != nil {
		t.Fatal(e)
	}
	if e := os.Remove(path); e != nil {
		t.Fatal(e)
	}
	if _, e := s.db.enqueue(msg); e != nil {
		t.Fatal("lost duplicate receipt", e)
	}
	s.poll(t.Context(), "t", false)
	rows, e := load(s.db.db, "t")
	if e != nil || len(f.inputs) != 1 || len(rows) != 1 || rows[0].state != "paused" {
		t.Fatal(rows, e, f.inputs)
	}
}

// Delay rendering until the upstream reader has consumed the next delta.
func TestWebSocketHistoryBoundary(t *testing.T) {
	upgrade := websocket.Upgrader{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, err := upgrade.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer ws.Close()
		var req Object
		if ws.ReadJSON(&req) != nil {
			return
		}
		for _, msg := range []Object{
			{"method": "before"}, {"id": req["id"], "result": Object{"data": []any{}}}, {"method": "after"},
		} {
			if ws.WriteJSON(msg) != nil {
				return
			}
		}
		_, _, _ = ws.ReadMessage()
	}))
	defer srv.Close()
	ws, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(srv.URL, "http"), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer ws.Close()
	engine := &Codex{socket: ws, waiting: map[string]pendingCall{}, done: make(chan struct{})}
	a, b := net.Pipe()
	defer b.Close()
	c := newPeer(a)
	defer c.close()
	after := make(chan struct{})
	go engine.Run(func(msg Object) {
		c.pushRawEvent([]byte(str(msg["method"]) + "\n"))
		if msg["method"] == "after" {
			close(after)
		}
	})
	timeout, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	ctx, respond := c.orderedReply(timeout)
	got, err := engine.Call(ctx, "thread/items/list", Object{})
	if err != nil {
		t.Fatal(err)
	}
	select {
	case <-after:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	respond(got)
	go c.write()
	b.SetReadDeadline(time.Now().Add(time.Second))
	sc := bufio.NewScanner(b)
	for _, want := range []string{"before", `{"data":[]}`, "after"} {
		if !sc.Scan() || sc.Text() != want {
			t.Fatalf("want %s got %s", want, sc.Text())
		}
	}
}

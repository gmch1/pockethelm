package host

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

type fake struct {
	mu       sync.Mutex
	active   bool
	text     string
	refusal  error
	external []any
	calls    []string
	inputs   []string
	answers  int
}

func (f *fake) Respond(Object) error { f.mu.Lock(); defer f.mu.Unlock(); f.answers++; return nil }
func (f *fake) Call(_ context.Context, m string, p Object) (Object, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	status, phase := "idle", "completed"
	if f.active {
		status, phase = "active", "inProgress"
	}
	thread := Object{"id": "t", "name": "检查图片加载", "cwd": "/workspace/demo", "updatedAt": 1, "status": Object{"type": status}}
	switch m {
	case "thread/list":
		return Object{"data": []any{thread}}, nil
	case "thread/read", "thread/resume":
		return Object{"thread": thread, "approvalPolicy": "never", "sandbox": Object{"type": "dangerFullAccess"}}, nil
	case "thread/turns/list":
		return Object{"data": []any{Object{"id": "run", "status": phase}}}, nil
	case "thread/items/list":
		return Object{"data": []any{Object{"turnId": "run", "item": Object{"type": "agentMessage", "id": "reply", "text": f.text}}}}, nil
	case "thread/queue/list":
		return Object{"data": f.external}, nil
	case "turn/interrupt":
		return Object{}, nil
	case "turn/start", "turn/steer", "thread/queue/add":
		f.calls = append(f.calls, m)
		text := str(object(array(p["input"])[0])["text"])
		f.inputs = append(f.inputs, text)
		if f.refusal != nil {
			return nil, f.refusal
		}
		if m == "turn/steer" {
			if str(p["expectedTurnId"]) != "run" || !f.active {
				return nil, reject("任务已结束")
			}
			f.text = "已收到：" + text
			return Object{"turnId": "run"}, nil
		}
		return Object{"queuedSubmission": Object{"id": "native", "clientUserMessageId": p["clientUserMessageId"]}}, nil
	default:
		return nil, reject("unexpected " + m)
	}
}
func payload(id string) Object {
	return Object{"threadId": "t", "clientUserMessageId": id, "input": []any{Object{"type": "text", "text": id}}}
}
func prepare(t *testing.T) (*Server, *fake) {
	t.Helper()
	db, err := OpenStore(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	f := &fake{active: true, text: "已检查缩略图"}
	return New(db, f), f
}
func enqueue(t *testing.T, s *Server, id string) Object {
	t.Helper()
	r, e := s.route(t.Context(), "thread/queue/add", payload(id))
	if e != nil {
		t.Fatal(e)
	}
	return Object{"threadId": "t", "queuedSubmissionId": r["queuedSubmissionId"], "expectedTurnId": "run", "hostRevision": 1}
}
func TestEditedAndPromoted(t *testing.T) {
	s, f := prepare(t)
	enqueue(t, s, "A")
	b := enqueue(t, s, "B")
	b["input"] = payload("edited")["input"]
	if _, e := s.route(t.Context(), "thread/queue/update", b); e != nil {
		t.Fatal(e)
	}
	if _, e := s.route(t.Context(), "queue.promote", b); e == nil {
		t.Fatal("stale update")
	}
	b["hostRevision"] = 2
	b["input"] = payload("stale")["input"]
	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() { s.route(t.Context(), "queue.promote", b) })
	}
	wg.Wait()
	enqueue(t, s, "B")
	if fmt.Sprint(f.inputs) != "[edited]" {
		t.Fatal(f.inputs)
	}
	rows, e := load(s.db.db, "t")
	if e != nil || len(rows) != 1 || rows[0].client != "A" {
		t.Fatal(rows, e)
	}
}
func TestOfflineDrainAndExternalQueue(t *testing.T) {
	s, f := prepare(t)
	a := enqueue(t, s, "A")
	b := enqueue(t, s, "B")
	revs := Object{str(a["queuedSubmissionId"]): 1, str(b["queuedSubmissionId"]): 1}
	p := Object{"threadId": "t", "queuedSubmissionIds": []any{b["queuedSubmissionId"], a["queuedSubmissionId"]}, "hostRevisions": revs}
	if _, e := s.route(t.Context(), "thread/queue/reorder", p); e != nil {
		t.Fatal(e)
	}
	if _, e := s.route(t.Context(), "thread/queue/reorder", p); e == nil {
		t.Fatal("replayed reorder")
	}
	s.poll(t.Context(), "t", false)
	f.active = false
	f.external = []any{Object{"id": "unrelated"}}
	s.poll(t.Context(), "t", false)
	if len(f.calls) != 0 {
		t.Fatal(f.calls)
	}
	f.external = nil
	s.poll(t.Context(), "t", false)
	s.poll(t.Context(), "t", false)
	if fmt.Sprint(f.inputs) != "[B A]" {
		t.Fatal(f.inputs)
	}
}
func TestEmptyQueueRemainsJsonArray(t *testing.T) {
	s, _ := prepare(t)
	enqueue(t, s, "B")
	p := Object{"threadId": "t", "hostRevision": 1, "expectedTurnId": "run"}
	rows, _ := load(s.db.db, "t")
	p["queuedSubmissionId"] = rows[0].id
	if _, err := s.route(t.Context(), "queue.promote", p); err != nil {
		t.Fatal(err)
	}
	result, err := s.route(t.Context(), "thread/queue/list", Object{"threadId": "t"})
	if err != nil || string(encode(result["data"])) != "[]" {
		t.Fatal(result, err)
	}
}

func TestUncertainNeverResends(t *testing.T) {
	s, f := prepare(t)
	b := enqueue(t, s, "A")
	f.refusal = errors.New("lost")
	if _, e := s.route(t.Context(), "queue.promote", b); e == nil {
		t.Fatal("missing error")
	}
	f.active = false
	f.refusal = nil
	s.poll(t.Context(), "t", false)
	rows, _ := load(s.db.db, "t")
	if len(rows) != 1 || rows[0].state != "unknown" || len(f.calls) != 1 {
		t.Fatal(rows)
	}
}
func TestRecoveryAndDirectReceipts(t *testing.T) {
	path := filepath.Join(t.TempDir(), "db")
	store, e := OpenStore(path)
	if e != nil {
		t.Fatal(e)
	}
	f := &fake{active: true}
	s := New(store, f)
	enqueue(t, s, "X")
	if _, e = store.claim("t", nil); e != nil {
		t.Fatal(e)
	}
	p := payload("direct")
	p["expectedTurnId"] = "run"
	if _, e = s.route(t.Context(), "turn/steer", p); e != nil {
		t.Fatal(e)
	}
	store.Close()
	store, e = OpenStore(path)
	if e != nil {
		t.Fatal(e)
	}
	defer store.Close()
	s = New(store, f)
	rows, _ := load(store.db, "t")
	if len(rows) != 1 || rows[0].state != "unknown" {
		t.Fatal("lost dispatch")
	}
	if _, e = s.route(t.Context(), "turn/steer", p); e != nil || len(f.calls) != 1 {
		t.Fatal(f.calls, e)
	}
	p["input"] = payload("different")["input"]
	if _, e = s.route(t.Context(), "turn/steer", p); e == nil {
		t.Fatal("overwrote accepted request")
	}
}
func TestSessionFollowAndSingleApproval(t *testing.T) {
	s, f := prepare(t)
	left, right := net.Pipe()
	defer left.Close()
	left.SetDeadline(time.Now().Add(3 * time.Second))
	go s.Serve(t.Context(), right)
	scan := bufio.NewScanner(left)
	recv := func() Object {
		t.Helper()
		if !scan.Scan() {
			t.Fatal(scan.Err())
		}
		o, e := decode(scan.Bytes())
		if e != nil {
			t.Fatal(e)
		}
		return o
	}
	fmt.Fprintln(left, `{"id":1,"method":"initialize"}`)
	recv()
	fmt.Fprintln(left, `{"id":2,"method":"session.follow","params":{"threadId":"t"}}`)
	recv()
	s.poll(t.Context(), "t", true)
	recv()
	s.poll(t.Context(), "t", true)
	f.text = "同一回合的新内容"
	s.poll(t.Context(), "t", true)
	if fmt.Sprint(object(recv()["params"])["seq"]) != "2" {
		t.Fatal("stale tail")
	}
	s.Notify(Object{"id": 17, "method": "item/commandExecution/requestApproval", "params": Object{"threadId": "t"}})
	if fmt.Sprint(recv()["id"]) != "17" {
		t.Fatal("wrong id")
	}
	for range 2 {
		fmt.Fprintln(left, `{"id":17,"result":{"decision":"decline"}}`)
	}
	recv()
	fmt.Fprintln(left, `{"id":3,"method":"session.follow","params":{}}`)
	recv()
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.answers != 1 {
		t.Fatal(f.answers)
	}
}

// Optional local-only bridge for the Android UI test, never built into pockethelmd.
func TestPhoneFixture(t *testing.T) {
	file := os.Getenv("POCKETHELM_UI_FIXTURE")
	if file == "" {
		t.Skip("set POCKETHELM_UI_FIXTURE for the Android test")
	}
	s, f := prepare(t)
	enqueue(t, s, "先检查内存")
	listener, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	defer listener.Close()
	if e := os.WriteFile(file, []byte(fmt.Sprint(listener.Addr().(*net.TCPAddr).Port)), 0600); e != nil {
		t.Fatal(e)
	}
	listener.(*net.TCPListener).SetDeadline(time.Now().Add(3 * time.Minute))
	c, e := listener.Accept()
	if e != nil {
		t.Fatal(e)
	}
	c.SetDeadline(time.Now().Add(time.Minute))
	go s.Work(t.Context())
	go func() {
		tick := time.NewTicker(100 * time.Millisecond)
		defer tick.Stop()
		for {
			select {
			case <-t.Context().Done():
				return
			case <-tick.C:
				f.mu.Lock()
				sent := len(f.calls) > 0
				f.mu.Unlock()
				if !sent {
					continue
				}
				select {
				case <-t.Context().Done():
					return
				case <-time.After(2 * time.Second):
				}
				f.mu.Lock()
				f.text = "内存检查通过"
				f.mu.Unlock()
				return
			}
		}
	}()
	s.Serve(t.Context(), c)
	f.mu.Lock()
	defer f.mu.Unlock()
	if fmt.Sprint(f.calls) != "[turn/steer]" || fmt.Sprint(f.inputs) != "[先检查图片缓存]" {
		t.Fatal("unexpected dispatch", f.calls)
	}
}

func TestMessageIdentityCannotChangeIntent(t *testing.T) {
	s, f := prepare(t)
	enqueue(t, s, "A")
	p := payload("A")
	p["expectedTurnId"] = "run"
	if _, e := s.route(t.Context(), "turn/steer", p); e == nil {
		t.Fatal("queued message went directly to engine")
	}
	b := payload("B")
	b["expectedTurnId"] = "run"
	if _, e := s.route(t.Context(), "turn/steer", b); e != nil {
		t.Fatal(e)
	}
	if _, e := s.route(t.Context(), "thread/queue/add", payload("B")); e == nil {
		t.Fatal("direct message queued twice")
	}
	if fmt.Sprint(f.inputs) != "[B]" {
		t.Fatal(f.inputs)
	}
}

func TestPausedAfterRejectRequiresExplicitResume(t *testing.T) {
	s, f := prepare(t)
	p := enqueue(t, s, "A")
	p["expectedTurnId"] = "earlier"
	if _, e := s.route(t.Context(), "queue.promote", p); e == nil {
		t.Fatal("wrong turn accepted")
	}
	f.active = false
	s.poll(t.Context(), "t", false)
	rows, _ := load(s.db.db, "t")
	if len(rows) != 1 || rows[0].state != "paused" || len(f.calls) != 1 {
		t.Fatal(rows)
	}
	if _, e := s.route(t.Context(), "thread/archive", Object{"threadId": "t"}); e == nil {
		t.Fatal("archived pending work")
	}
	p["hostRevision"] = rows[0].rev
	if _, e := s.route(t.Context(), "queue.resume", p); e != nil {
		t.Fatal(e)
	}
	s.poll(t.Context(), "t", false)
	if fmt.Sprint(f.calls) != "[turn/steer thread/queue/add]" {
		t.Fatal(f.calls)
	}
}

package host

import (
	"bufio"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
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

func TestHostChunkedFileReadAndSecurityBoundaries(t *testing.T) {
	s, _ := prepare(t)
	base := t.TempDir()
	realRoot := filepath.Join(base, "real-root")
	if err := os.MkdirAll(realRoot, 0o700); err != nil {
		t.Fatal(err)
	}
	// Simulate an OS-level symlink ancestor (like /var -> /private/var or /home -> /mnt/home).
	linkRoot := filepath.Join(base, "link-root")
	if err := os.Symlink(realRoot, linkRoot); err != nil {
		t.Fatal(err)
	}
	content := make([]byte, 700*1024)
	for i := range content {
		content[i] = byte(i % 251)
	}
	target := filepath.Join(linkRoot, "report.bin")
	if err := os.WriteFile(filepath.Join(realRoot, "report.bin"), content, 0o600); err != nil {
		t.Fatal(err)
	}
	// File outside allowedRoot via project-internal symlink must be rejected.
	outside := filepath.Join(base, "secret.txt")
	_ = os.WriteFile(outside, []byte("secret"), 0o600)
	escape := filepath.Join(realRoot, "escape.txt")
	if err := os.Symlink(outside, escape); err != nil {
		t.Fatal(err)
	}

	info, err := s.route(t.Context(), "host/fileInfo", Object{
		"path":         target,
		"allowedRoots": []any{linkRoot},
	})
	if err != nil {
		t.Fatalf("host/fileInfo failed across ancestor symlink: %v", err)
	}
	if fmt.Sprint(info["sizeBytes"]) != fmt.Sprint(len(content)) {
		t.Fatalf("unexpected size: %v", info)
	}
	if _, err := s.route(t.Context(), "host/fileInfo", Object{
		"path":         filepath.Join(linkRoot, "escape.txt"),
		"allowedRoots": []any{linkRoot},
	}); err == nil {
		t.Fatal("symlink escape should be rejected")
	}

	var assembled []byte
	offset := int64(0)
	for {
		chunk, err := s.route(t.Context(), "host/readFileChunk", Object{
			"path":         target,
			"offset":       offset,
			"limit":        256 * 1024,
			"allowedRoots": []any{linkRoot},
		})
		if err != nil {
			t.Fatalf("chunk read failed at %d: %v", offset, err)
		}
		b64 := str(chunk["dataBase64"])
		dec, err := decodeBase64(b64)
		if err != nil {
			t.Fatal(err)
		}
		assembled = append(assembled, dec...)
		offset += int64(len(dec))
		if chunk["eof"] == true {
			break
		}
	}
	if string(assembled) != string(content) {
		t.Fatalf("chunked read mismatch: got %d bytes want %d", len(assembled), len(content))
	}

	// fs/writeFile & fs/remove must reject arbitrary host paths; host/fileInfo must reject empty or "/" roots.
	if _, err := s.route(t.Context(), "host/fileInfo", Object{"path": target, "allowedRoots": []any{}}); err == nil {
		t.Fatal("empty allowedRoots must be rejected")
	}
	if _, err := s.route(t.Context(), "host/fileInfo", Object{"path": target, "allowedRoots": []any{"/"}}); err == nil {
		t.Fatal("root '/' allowedRoots must be rejected")
	}
	if _, err := s.route(t.Context(), "fs/readFile", Object{"path": "/dev/zero"}); err == nil {
		t.Fatal("non-regular /dev/zero must be rejected")
	}
	if _, err := s.route(t.Context(), "fs/writeFile", Object{"path": "/etc/evil", "dataBase64": "QQ=="}); err == nil {
		t.Fatal("arbitrary fs/writeFile must be rejected")
	}
	if _, err := s.route(t.Context(), "fs/remove", Object{"path": outside}); err == nil {
		t.Fatal("arbitrary fs/remove must be rejected")
	}
}

func decodeBase64(s string) ([]byte, error) {
	return base64.StdEncoding.DecodeString(s)
}

type pagedFake struct {
	fake
	readErr error
	pages   map[string]Object
}

func (f *pagedFake) Call(ctx context.Context, m string, p Object) (Object, error) {
	if m == "thread/list" && f.readErr != nil {
		return nil, f.readErr
	}
	if m == "thread/items/list" && f.pages != nil {
		if page, ok := f.pages[str(p["cursor"])]; ok {
			return page, nil
		}
	}
	return f.fake.Call(ctx, m, p)
}

func TestReadOnlyTimeoutReturnsRpcErrorWithoutClosingConnection(t *testing.T) {
	db, err := OpenStore(filepath.Join(t.TempDir(), "ro.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	pf := &pagedFake{fake: fake{active: false, text: "ok"}, readErr: context.DeadlineExceeded}
	s := New(db, pf)
	left, right := net.Pipe()
	defer left.Close()
	_ = left.SetDeadline(time.Now().Add(3 * time.Second))
	go s.Serve(t.Context(), right)
	scan := bufio.NewScanner(left)
	recv := func() Object {
		t.Helper()
		if !scan.Scan() {
			t.Fatalf("connection closed unexpectedly: %v", scan.Err())
		}
		o, e := decode(scan.Bytes())
		if e != nil {
			t.Fatal(e)
		}
		return o
	}
	fmt.Fprintln(left, `{"id":1,"method":"initialize"}`)
	initAck := recv()
	if object(object(initAck["result"])["capabilities"])["chunkedFileRead"] != true {
		t.Fatalf("missing chunkedFileRead capability: %v", initAck)
	}
	fmt.Fprintln(left, `{"id":2,"method":"thread/list","params":{}}`)
	errResp := recv()
	if object(errResp["error"]) == nil {
		t.Fatalf("expected JSON-RPC error for read-only failure, got %v", errResp)
	}
	// Connection must remain alive for subsequent calls!
	pf.readErr = nil
	fmt.Fprintln(left, `{"id":3,"method":"thread/list","params":{}}`)
	okResp := recv()
	if object(okResp["result"]) == nil {
		t.Fatalf("expected healthy response after read-only error, got %v", okResp)
	}
}

func TestNotifyFiltersItemDeltasByFollowedThread(t *testing.T) {
	s, _ := prepare(t)
	left, right := net.Pipe()
	defer left.Close()
	_ = left.SetDeadline(time.Now().Add(3 * time.Second))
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
	fmt.Fprintln(left, `{"id":2,"method":"session.follow","params":{"threadId":"t1"}}`)
	recv()
	// Delta for another thread t2 must be filtered out; delta for t1 must arrive.
	s.Notify(Object{"method": "item/agentMessage/delta", "params": Object{"threadId": "t2", "itemId": "x", "delta": "noise"}})
	s.Notify(Object{"method": "item/agentMessage/delta", "params": Object{"threadId": "t1", "itemId": "y", "delta": "wanted"}})
	got := recv()
	if str(object(got["params"])["threadId"]) != "t1" {
		t.Fatalf("expected only t1 delta, got %v", got)
	}
	// Returning to the list clears the subscription. Creating a new thread
	// must select it again without replaying events from the previous thread.
	fmt.Fprintln(left, `{"id":3,"method":"session.follow","params":{"threadId":""}}`)
	recv()
	fmt.Fprintln(left, `{"id":4,"method":"session.follow","params":{"threadId":"new"}}`)
	recv()
	for _, method := range []string{"item/agentMessage/delta", "item/completed"} {
		s.Notify(Object{"method": method, "params": Object{"threadId": "t1"}})
		s.Notify(Object{"method": method, "params": Object{"threadId": "new"}})
		frame := recv()
		if frame["method"] != method || object(frame["params"])["threadId"] != "new" {
			t.Fatalf("incorrect event after resubscribing: %v", frame)
		}
	}
}

func TestUnknownQueueConfirmedAcrossPages(t *testing.T) {
	db, err := OpenStore(filepath.Join(t.TempDir(), "pages.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	pf := &pagedFake{
		fake: fake{active: false, text: "many"},
		pages: map[string]Object{
			"": {
				"data":       []any{Object{"turnId": "run", "item": Object{"type": "agentMessage", "id": "m1", "text": "reply"}}},
				"nextCursor": "p2",
			},
			"p2": {
				"data": []any{Object{"turnId": "run", "item": Object{"type": "userMessage", "id": "u1", "clientId": "A"}}},
			},
		},
	}
	s := New(db, pf)
	b := enqueue(t, s, "A")
	pf.refusal = errors.New("lost")
	_, _ = s.route(t.Context(), "queue.promote", b)
	pf.refusal = nil
	s.poll(t.Context(), "t", false)
	rows, err := load(db.db, "t")
	if err != nil || len(rows) != 0 {
		t.Fatalf("expected unknown row confirmed across page 2, got rows=%v err=%v", rows, err)
	}
}

type notLoadedFake struct {
	fake
	loaded bool
}

func (f *notLoadedFake) Call(ctx context.Context, m string, p Object) (Object, error) {
	switch m {
	case "thread/read":
		f.mu.Lock()
		st := "notLoaded"
		if f.loaded {
			st = "idle"
		}
		f.mu.Unlock()
		return Object{"thread": Object{"id": "t", "status": Object{"type": st}}}, nil
	case "thread/resume":
		f.mu.Lock()
		f.loaded = true
		f.mu.Unlock()
		return Object{"thread": Object{"id": "t", "status": Object{"type": "idle"}}}, nil
	case "thread/queue/list":
		f.mu.Lock()
		loaded := f.loaded
		f.mu.Unlock()
		if !loaded {
			return nil, errors.New("thread not loaded")
		}
		return Object{"data": []any{}}, nil
	}
	return f.fake.Call(ctx, m, p)
}

func TestPollResumesNotLoadedBeforeQueueList(t *testing.T) {
	db, err := OpenStore(filepath.Join(t.TempDir(), "notloaded.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	nf := &notLoadedFake{fake: fake{active: false, text: "queued-for-evicted"}}
	s := New(db, nf)
	enqueue(t, s, "A")
	s.poll(t.Context(), "t", false)
	if !nf.loaded {
		t.Fatal("expected poll() to resume notLoaded thread before thread/queue/list")
	}
	if len(nf.calls) != 1 {
		t.Fatalf("expected queued message to dispatch after resume, got calls=%v", nf.calls)
	}
}

type mediaAndCompactFake struct {
	fake
	lastListParams Object
	listResp       Object
	readResp       Object
}

func (f *mediaAndCompactFake) Call(ctx context.Context, m string, p Object) (Object, error) {
	if m == "thread/items/list" {
		f.mu.Lock()
		f.lastListParams = cloneObject(p)
		resp := f.listResp
		f.mu.Unlock()
		return resp, nil
	}
	if m == "thread/items/read" {
		f.mu.Lock()
		resp := f.readResp
		f.mu.Unlock()
		return resp, nil
	}
	return f.fake.Call(ctx, m, p)
}

func TestStripMediaAndCompactHistory(t *testing.T) {
	db, err := OpenStore(filepath.Join(t.TempDir(), "compact.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()

	hugeB64 := "data:image/png;base64," + strings.Repeat("A", 2048)
	hugeOutput := strings.Repeat("中", 9000) + "TAIL_MARKER"
	hugeDiff := strings.Repeat("+line\n", 3000)
	hugePlan := strings.Repeat("p", 30000)
	hugeAgent := strings.Repeat("回", 25000)

	fixture := Object{
		"data": []any{
			Object{"turnId": "turn-1", "item": Object{
				"type": "imageGeneration", "id": "img1", "status": "completed",
				"savedPath": "/tmp/out.png", "result": strings.Repeat("B", 10000),
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "userMessage", "id": "u1", "clientId": "c1",
				"content": []any{
					Object{"type": "image", "url": hugeB64},
					Object{"type": "text", "text": "hello"},
				},
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "reasoning", "id": "r1",
				"summary": []any{"step"}, "encrypted_content": "secret", "encryptedContent": "secret2",
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "commandExecution", "id": "cmd1", "status": "completed",
				"command": "cat big", "aggregatedOutput": hugeOutput,
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "fileChange", "id": "fc1", "status": "completed",
				"changes": []any{Object{"path": "a.kt", "diff": hugeDiff}},
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "fileChange", "id": "fc-live", "status": "inProgress",
				"changes": []any{Object{"path": "live.kt", "diff": hugeDiff}},
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "dynamicToolCall", "id": "dt1", "status": "completed", "tool": "fetch",
				"contentItems": []any{
					Object{"type": "inputImage", "imageUrl": hugeB64},
					Object{"type": "inputText", "text": strings.Repeat("x", 9000)},
				},
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "mcpToolCall", "id": "mcp1", "status": "completed", "server": "s", "tool": "t",
				"result": Object{"html": "<tag>" + strings.Repeat("y", 9000)},
				"error":  strings.Repeat("e", 9000),
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "plan", "id": "p1", "status": "completed", "text": hugePlan,
			}},
			Object{"turnId": "turn-1", "item": Object{
				"type": "agentMessage", "id": "a1", "status": "completed", "text": hugeAgent,
			}},
		},
	}

	mf := &mediaAndCompactFake{listResp: fixture, readResp: fixture}
	s := New(db, mf)

	// 1. Legacy client (no pockethelmCompact): strips media, keeps full text & diff, never mutates fixture.
	legacy, err := s.route(t.Context(), "thread/items/list", Object{"threadId": "t", "limit": 100})
	if err != nil {
		t.Fatal(err)
	}
	lItems := array(legacy["data"])
	imgLegacy := object(object(lItems[0])["item"])
	if _, has := imgLegacy["result"]; has || str(imgLegacy["savedPath"]) != "/tmp/out.png" {
		t.Fatalf("expected imageGeneration.result stripped & savedPath kept: %v", imgLegacy)
	}
	cmdLegacy := object(object(lItems[3])["item"])
	if str(cmdLegacy["aggregatedOutput"]) != hugeOutput {
		t.Fatalf("legacy client should not receive truncated commandExecution output")
	}
	// Fixture itself must remain unmutated (copy-on-write).
	if str(object(object(array(fixture["data"])[0])["item"])["result"]) == "" {
		t.Fatal("fixture was mutated in place")
	}

	// 2. Compact client: pockethelmCompact stripped before upstream, media stripped, terminal big fields truncated.
	compact, err := s.route(t.Context(), "thread/items/list", Object{"threadId": "t", "limit": 20, "pockethelmCompact": true})
	if err != nil {
		t.Fatal(err)
	}
	if _, leaked := mf.lastListParams["pockethelmCompact"]; leaked {
		t.Fatal("pockethelmCompact must not leak to upstream codex engine")
	}
	cItems := array(compact["data"])
	uItem := object(object(cItems[1])["item"])
	if _, hasUrl := object(array(uItem["content"])[0])["url"]; hasUrl {
		t.Fatal("userMessage data: url should be stripped")
	}
	rItem := object(object(cItems[2])["item"])
	if _, h1 := rItem["encrypted_content"]; h1 {
		t.Fatal("reasoning encrypted_content should be stripped")
	}
	if _, h2 := rItem["encryptedContent"]; h2 {
		t.Fatal("reasoning encryptedContent should be stripped")
	}
	cmdCompact := object(object(cItems[3])["item"])
	if utf16Len(str(cmdCompact["aggregatedOutput"])) > compactToolLimit {
		t.Fatalf("commandExecution preview exceeded limit: %d", utf16Len(str(cmdCompact["aggregatedOutput"])))
	}
	if !strings.Contains(str(cmdCompact["aggregatedOutput"]), "TAIL_MARKER") {
		t.Fatal("expected tail preserved in truncated preview")
	}
	if cmdCompact["pockethelmOriginalLength"] != utf16Len(hugeOutput) {
		t.Fatalf("expected UTF-16 length %d, got %v", utf16Len(hugeOutput), cmdCompact["pockethelmOriginalLength"])
	}
	fcCompact := object(object(cItems[4])["item"])
	ch0 := object(array(fcCompact["changes"])[0])
	if ch0["pockethelmTruncated"] != true || ch0["pockethelmOriginalLines"] != 3001 {
		t.Fatalf("unexpected compact fileChange metadata: %v", ch0)
	}
	wantVer := digestParts("turn-1", "fc1", "a.kt", hugeDiff)[:12]
	if str(ch0["pockethelmVersion"]) != wantVer {
		t.Fatalf("version mismatch: got %q want %q", str(ch0["pockethelmVersion"]), wantVer)
	}
	// inProgress fileChange must NOT be compact-truncated (protects pending approvals).
	fcLive := object(object(cItems[5])["item"])
	if str(object(array(fcLive["changes"])[0])["diff"]) != hugeDiff {
		t.Fatal("inProgress fileChange must not be truncated")
	}
	// dynamicToolCall.contentItems must remain a JSON array.
	dtCompact := object(object(cItems[6])["item"])
	if arr := array(dtCompact["contentItems"]); len(arr) != 1 {
		t.Fatalf("dynamicToolCall.contentItems must remain an array, got %T %v", dtCompact["contentItems"], dtCompact["contentItems"])
	}
	// mcpToolCall truncates both result and error.
	mcpCompact := object(object(cItems[7])["item"])
	if utf16Len(str(mcpCompact["result"])) > compactToolLimit || utf16Len(str(mcpCompact["error"])) > compactToolLimit {
		t.Fatal("mcpToolCall result and error must both be truncated")
	}
	// plan < 120k must NOT be truncated.
	planCompact := object(object(cItems[8])["item"])
	if str(planCompact["text"]) != hugePlan || planCompact["pockethelmOriginalLength"] != nil {
		t.Fatal("plan under 120k must not be truncated")
	}
	// agentMessage > 24k IS truncated with UTF-16 originalLength.
	agentCompact := object(object(cItems[9])["item"])
	if utf16Len(str(agentCompact["text"])) > compactMessageLimit || agentCompact["pockethelmOriginalLength"] != 25000 {
		t.Fatalf("unexpected agentMessage compact result: len=%d orig=%v", utf16Len(str(agentCompact["text"])), agentCompact["pockethelmOriginalLength"])
	}

	// 3. thread/items/read strips media (no 10MB base64 blobs) but NEVER truncates text/diffs.
	readFull, err := s.route(t.Context(), "thread/items/read", Object{"threadId": "t", "turnId": "turn-1", "itemIds": []any{"cmd1", "img1"}})
	if err != nil {
		t.Fatal(err)
	}
	rItems := array(readFull["data"])
	if _, has := object(object(rItems[0])["item"])["result"]; has {
		t.Fatal("thread/items/read should strip unused imageGeneration.result")
	}
	if str(object(object(rItems[3])["item"])["aggregatedOutput"]) != hugeOutput {
		t.Fatal("thread/items/read must keep full untruncated tool output")
	}

	// 4. Notify strips media on item/completed before encoding to peers.
	left, right := net.Pipe()
	defer left.Close()
	_ = left.SetDeadline(time.Now().Add(3 * time.Second))
	go s.Serve(t.Context(), right)
	scan := bufio.NewScanner(left)
	fmt.Fprintln(left, `{"id":1,"method":"initialize"}`)
	if !scan.Scan() {
		t.Fatal(scan.Err())
	}
	initAck, _ := decode(scan.Bytes())
	if object(object(initAck["result"])["capabilities"])["compactHistory"] != true {
		t.Fatalf("missing compactHistory capability: %v", initAck)
	}
	s.Notify(Object{
		"method": "item/completed",
		"params": Object{
			"threadId": "t",
			"item": Object{
				"type": "imageGeneration", "id": "live-img", "status": "completed",
				"savedPath": "/tmp/live.png", "result": strings.Repeat("Z", 10000),
			},
		},
	})
	if !scan.Scan() {
		t.Fatal(scan.Err())
	}
	ev, _ := decode(scan.Bytes())
	evItem := object(object(ev["params"])["item"])
	if _, has := evItem["result"]; has || str(evItem["savedPath"]) != "/tmp/live.png" {
		t.Fatalf("Notify item/completed did not strip imageGeneration.result: %v", evItem)
	}
}

type approvalRecorder struct {
	*fake
	replies []Object
}

func (f *approvalRecorder) Respond(o Object) error {
	f.replies = append(f.replies, o)
	return nil
}

func TestApprovalOverflowPreservesReplayAndOldestAnswer(t *testing.T) {
	s, f := prepare(t)
	recorder := &approvalRecorder{fake: f}
	s.engine = recorder
	for i := 1; i <= maxPending+1; i++ {
		s.Notify(Object{"id": i, "method": "item/commandExecution/requestApproval", "params": Object{"threadId": "t"}})
	}
	if len(recorder.replies) != 1 || recorder.replies[0]["id"] != maxPending+1 || recorder.replies[0]["error"] == nil {
		t.Fatalf("overflow must reject only the new request: %v", recorder.replies)
	}
	phone, host := net.Pipe()
	defer phone.Close()
	phone.SetDeadline(time.Now().Add(3 * time.Second))
	go s.Serve(t.Context(), host)
	fmt.Fprintln(phone, `{"id":0,"method":"initialize"}`)
	scan := bufio.NewScanner(phone)
	for i := 0; i <= maxPending; i++ {
		if !scan.Scan() {
			t.Fatal(scan.Err())
		}
		frame, err := decode(scan.Bytes())
		if err != nil || fmt.Sprint(frame["id"]) != fmt.Sprint(i) {
			t.Fatalf("missing replay %d: %v", i, frame)
		}
	}
	s.answer(Object{"id": 1, "result": Object{"decision": "decline"}})
	if len(recorder.replies) != 2 || recorder.replies[1]["id"] != 1 {
		t.Fatal("oldest answer lost")
	}
	s.Notify(Object{"id": maxPending + 2, "method": "item/commandExecution/requestApproval", "params": Object{"threadId": "t"}})
	if len(recorder.replies) != 2 {
		t.Fatal("slot was not released")
	}
}

type queueReceiptFake struct {
	*fake
	receipt Object
	sends   int
}

func (f *queueReceiptFake) Call(ctx context.Context, m string, p Object) (Object, error) {
	if m == "thread/queue/add" {
		f.sends++
		return f.receipt, nil
	}
	return f.fake.Call(ctx, m, p)
}
func TestQueueReceiptMatchesSubmission(t *testing.T) {
	row := Object{"id": "q", "clientUserMessageId": "mine"}
	for _, tc := range []struct {
		name     string
		receipt  Object
		accepted bool
	}{
		{"legacy", Object{"queuedSubmissionId": "q"}, true},
		{"nested", Object{"queuedSubmission": row}, true},
		{"both", Object{"queuedSubmissionId": "q", "queuedSubmission": row}, true},
		{"other-client", Object{"queuedSubmissionId": "q", "queuedSubmission": Object{"id": "q", "clientUserMessageId": "other"}}, false},
		{"other-queue-id", Object{"queuedSubmissionId": "q2", "queuedSubmission": row}, false},
		{"missing-id", Object{"queuedSubmission": Object{"clientUserMessageId": "mine"}}, false},
		{"null", Object{"queuedSubmissionId": "q", "queuedSubmission": nil}, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, f := prepare(t)
			f.active = false
			f.external = []any{}
			engine := &queueReceiptFake{fake: f, receipt: tc.receipt}
			s.engine = engine
			enqueue(t, s, "mine")
			s.poll(t.Context(), "t", false)
			s.poll(t.Context(), "t", false)
			rows, err := load(s.db.db, "t")
			if err != nil || engine.sends != 1 {
				t.Fatalf("sends=%d err=%v", engine.sends, err)
			}
			if tc.accepted {
				if len(rows) != 0 {
					t.Fatal("valid receipt not accepted")
				}
				return
			}
			if len(rows) != 1 || rows[0].state != "unknown" || len(array(rows[0].payload["input"])) == 0 {
				t.Fatalf("expected retained unknown: %v", rows)
			}
		})
	}
}

func TestMediaOmissionKeepsSurroundingToolText(t *testing.T) {
	image := "data:image/png;base64," + strings.Repeat("A", 2048)
	for _, prefix := range []string{"", "before: "} {
		text := prefix + image + "\nERROR: example"
		item := Object{"type": "functionCallOutput", "output": text}
		page := Object{"data": []any{Object{"item": item}}}
		event := stripNotifyMedia(Object{"params": Object{"item": item}})
		outputs := []Object{object(object(event["params"])["item"])}
		for _, result := range []Object{stripListMedia(page), compactListResult(page)} {
			outputs = append(outputs, object(object(array(result["data"])[0])["item"]))
		}
		for _, out := range outputs {
			if out["output"] != prefix+omittedImageLabel+"\nERROR: example" || item["output"] != text {
				t.Fatal("lost surrounding text or mutated original")
			}
		}
	}
}

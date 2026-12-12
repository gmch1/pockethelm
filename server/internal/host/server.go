package host

import (
	"bufio"
	"context"
	"errors"
	"hash/fnv"
	"net"
	"strings"
	"sync"
	"time"
)

const Version = 1

// Methods still consumed by the existing Codex UI. Clients cannot invoke an
// arbitrary upstream method through this transport.
var forwarded = func() map[string]bool {
	allowed := map[string]bool{}
	for _, m := range strings.Fields(`
 account/rateLimits/read model/list skills/list fs/getMetadata fs/readDirectory fs/readFile fs/writeFile fs/remove
 thread/archive thread/unarchive thread/list thread/search thread/read thread/resume thread/start
 thread/fork thread/goal/clear thread/goal/get thread/goal/set thread/items/list thread/items/read
 thread/name/set thread/prepareApprovedPlan thread/readState/update thread/settings/update thread/turns/list
 `) {
		allowed[m] = true
	}
	return allowed
}()

type Server struct {
	db      *Store
	engine  Engine
	mu      sync.Mutex
	peers   map[*peer]string
	pending map[string]Object
	locks   [64]sync.Mutex
	active  map[string]bool
}

func New(db *Store, engine Engine) *Server {
	return &Server{db: db, engine: engine, peers: map[*peer]string{}, pending: map[string]Object{}, active: map[string]bool{}}
}

type peer struct {
	conn net.Conn
	out  chan []byte
	done chan struct{}
	once sync.Once
}

func (c *peer) close() { c.once.Do(func() { close(c.done); c.conn.Close() }) }
func (c *peer) push(msg Object) {
	b := encode(msg)
	if len(b) > MaxFrame {
		c.close()
		return
	}
	select {
	case c.out <- append(b, '\n'):
	case <-c.done:
	default:
		c.close()
	}
}
func (c *peer) write() {
	defer c.close()
	for {
		select {
		case <-c.done:
			return
		case data := <-c.out:
			c.conn.SetWriteDeadline(time.Now().Add(15 * time.Second))
			if _, err := c.conn.Write(data); err != nil {
				return
			}
		}
	}
}

// Expose engine requests to all attached phones. The first answer consumes
// the request. The native connection generation is the lifetime of this Server.
func (s *Server) Notify(msg Object) {
	s.mu.Lock()
	defer s.mu.Unlock()
	method, p := str(msg["method"]), object(msg["params"])
	if id := msg["id"]; id != nil {
		s.pending[string(encode(id))] = msg
	}
	if method == "serverRequest/resolved" {
		delete(s.pending, string(encode(p["requestId"])))
	}
	if method == "turn/completed" {
		turn := str(object(p["turn"])["id"])
		for key, event := range s.pending {
			q := object(event["params"])
			if turn != "" && str(q["turnId"]) == turn && str(q["threadId"]) == str(p["threadId"]) {
				delete(s.pending, key)
			}
		}
	}
	for c := range s.peers {
		c.push(msg)
	}
}
func (s *Server) answer(msg Object) {
	k := string(encode(msg["id"]))
	s.mu.Lock()
	req := s.pending[k]
	delete(s.pending, k)
	s.mu.Unlock()
	if req != nil {
		if err := s.engine.Respond(Object{"id": req["id"], "result": msg["result"]}); err != nil {
			return
		}
		s.Notify(Object{"method": "serverRequest/resolved", "params": Object{"requestId": req["id"], "threadId": object(req["params"])["threadId"]}})
	}
}
func (s *Server) Serve(ctx context.Context, conn net.Conn) {
	c := &peer{conn: conn, out: make(chan []byte, 64), done: make(chan struct{})}
	defer func() { s.mu.Lock(); delete(s.peers, c); s.mu.Unlock(); c.close() }()
	go c.write()
	go func() {
		select {
		case <-ctx.Done():
			c.close()
		case <-c.done:
		}
	}()
	in := bufio.NewScanner(conn)
	in.Buffer(make([]byte, 8192), MaxFrame)
	ready := false
	slots := make(chan struct{}, 12)
	for in.Scan() {
		m, err := decode(in.Bytes())
		if err != nil {
			return
		}
		method := str(m["method"])
		id := m["id"]
		if !ready {
			if method != "initialize" || id == nil {
				return
			}
			c.push(Object{"id": id, "result": Object{"userAgent": "PocketHelm Host v1", "pockethelm": Version}})
			ready = true
			s.mu.Lock()
			s.peers[c] = ""
			for _, r := range s.pending {
				c.push(r)
			}
			s.mu.Unlock()
			continue
		}
		if method == "" && id != nil && m["result"] != nil {
			s.answer(m)
			continue
		}
		if id == nil {
			continue
		}
		p := object(m["params"])
		if p == nil {
			p = Object{}
		}
		if method == "session.follow" {
			s.mu.Lock()
			s.peers[c] = str(p["threadId"])
			s.mu.Unlock()
			c.push(Object{"id": id, "result": Object{"watching": str(p["threadId"])}})
			continue
		}
		select {
		case slots <- struct{}{}:
		case <-ctx.Done():
			return
		case <-c.done:
			return
		}
		go func() {
			defer func() { <-slots }()
			// Once received a write must not be cancelled by a phone disconnect.
			call, cancel := context.WithTimeout(ctx, 50*time.Second)
			defer cancel()
			result, err := s.route(call, method, p)
			if err != nil {
				var refused *Rejection
				if !errors.As(err, &refused) {
					// Native clients distinguish a definite rejection from an unknown write
					// outcome by transport closure. Never convert a timeout to a rejection.
					c.close()
					return
				}
				c.push(Object{"id": id, "error": refused})
				return
			}
			if result == nil {
				result = Object{}
			}
			c.push(Object{"id": id, "result": result})
		}()
	}
}

func (s *Server) queueChanged(t string) {
	s.Notify(Object{"method": "thread/queue/changed", "params": Object{"threadId": t}})
}
func (s *Server) lock(t string) func() {
	h := fnv.New32a()
	h.Write([]byte(t))
	l := &s.locks[h.Sum32()%uint32(len(s.locks))]
	l.Lock()
	return l.Unlock
}

func (s *Server) route(ctx context.Context, m string, p Object) (Object, error) {
	if forwarded[m] && m != "thread/archive" {
		return s.engine.Call(ctx, m, p)
	}
	t := str(p["threadId"])
	if t == "" {
		return nil, reject("请选择会话")
	}
	switch m {
	case "thread/queue/list":
		native, err := s.engine.Call(ctx, m, p)
		if err != nil {
			return nil, err
		}
		if native == nil {
			return nil, reject("没能读取待发消息，请重试。")
		}
		if str(p["cursor"]) != "" {
			return native, nil
		}
		rows, err := load(s.db.db, t)
		if err != nil {
			return nil, err
		}
		items := array(native["data"])
		if items == nil {
			items = []any{}
		}
		// External entries remain owned by Codex. The phone must not remove them
		// before steering a copy. De-duplicate during handover to the native queue.
		seen := map[string]bool{}
		for _, raw := range items {
			seen[str(object(raw)["clientUserMessageId"])] = true
		}
		for _, row := range rows {
			if !seen[row.client] {
				items = append(items, row.row())
			}
		}
		native["data"] = items
		return native, nil
	case "thread/archive", "thread/queue/add", "thread/queue/update", "thread/queue/reorder", "thread/queue/delete", "queue.resume", "queue.dismiss", "queue.promote", "turn/start", "turn/steer", "turn/interrupt":
	default:
		return nil, reject("开发机暂不支持此操作")
	}
	unlock := s.lock(t)
	defer unlock()
	switch m {
	case "thread/archive":
		rows, err := load(s.db.db, t)
		if err != nil {
			return nil, err
		}
		if len(rows) > 0 {
			return nil, reject("还有消息在排队，暂时不能归档。")
		}
		return s.engine.Call(ctx, m, p)
	case "turn/interrupt":
		if str(p["turnId"]) == "" {
			return nil, reject("找不到要停止的任务，请刷新后再试。")
		}
		if _, err := s.db.db.Exec("UPDATE inbox SET state='paused',rev=rev+1 WHERE thread=? AND state='waiting'", t); err != nil {
			return nil, err
		}
		s.queueChanged(t)
		return s.engine.Call(ctx, m, p)
	case "turn/start", "turn/steer":
		if m == "turn/steer" && str(p["expectedTurnId"]) == "" {
			return nil, reject("任务已结束，消息没有发出。")
		}
		return s.db.once(m, p, func() (Object, error) {
			if m == "turn/start" {
				rows, err := load(s.db.db, t)
				if err != nil {
					return nil, err
				}
				if len(rows) > 0 {
					return nil, reject("还有消息在排队，请先处理待发消息")
				}
			}
			result, err := s.engine.Call(ctx, m, p)
			if err == nil && m == "turn/steer" && (str(p["expectedTurnId"]) == "" || str(result["turnId"]) != str(p["expectedTurnId"])) {
				return nil, errLost
			}
			return result, err
		})
	case "thread/queue/add":
		result, err := s.db.enqueue(p)
		if err == nil {
			s.queueChanged(t)
		}
		return result, err
	case "queue.promote":
		if str(p["expectedTurnId"]) == "" {
			return nil, reject("任务已结束，消息仍在队列中")
		}
		return s.dispatch(ctx, t, p)
	default:
		result, err := s.db.mutate(m, p)
		if err == nil {
			s.queueChanged(t)
		}
		return result, err
	}
}

func (s *Server) dispatch(ctx context.Context, t string, p Object) (Object, error) {
	row, err := s.db.claim(t, p)
	if err != nil {
		return nil, err
	}
	s.queueChanged(t)
	method := "thread/queue/add"
	args := row.payload
	if p != nil {
		method = "turn/steer"
		args = Object{"threadId": t, "input": row.payload["input"], "clientUserMessageId": row.client, "expectedTurnId": p["expectedTurnId"]}
	}
	result, err := s.engine.Call(ctx, method, args)
	next := "unknown"
	if err == nil {
		if p != nil && str(result["turnId"]) == str(p["expectedTurnId"]) ||
			p == nil && (str(object(result["queuedSubmission"])["clientUserMessageId"]) == row.client || str(result["queuedSubmissionId"]) != "") {
			next = "done"
		} else {
			err = errLost
		}
	} else {
		var refused *Rejection
		if errors.As(err, &refused) {
			next = "paused"
		}
	}
	if e := finish(s.db.db, row.id, "dispatching", next); e != nil {
		return nil, e
	}
	s.queueChanged(t)
	return result, err
}

func (s *Server) poll(ctx context.Context, t string, watch bool) {
	// Never block an interactive write behind a read-only refresh.
	rows, err := load(s.db.db, t)
	if err != nil {
		return
	}
	var uncertain []entry
	for _, row := range rows {
		if row.state == "unknown" {
			uncertain = append(uncertain, row)
		}
	}
	var head Object
	if watch || len(uncertain) > 0 {
		head, err = s.engine.Call(ctx, "thread/items/list", Object{"threadId": t, "limit": 8, "sortDirection": "desc"})
		if err == nil && watch {
			seq, changed, e := s.db.observe(t, Object{"data": head["data"]})
			if e == nil && changed {
				s.Notify(Object{"method": "host/changed", "params": Object{"threadId": t, "seq": seq}})
			}
		}
	}
	if len(rows) == 0 {
		return
	}
	unlock := s.lock(t)
	defer unlock()
	if ctx.Err() != nil {
		return
	}
	if len(uncertain) > 0 {
		confirmed := map[string]bool{}
		for _, v := range array(head["data"]) {
			item := object(object(v)["item"])
			if str(item["type"]) == "userMessage" {
				confirmed[str(item["clientId"])] = true
			}
		}
		queue, e := s.engine.Call(ctx, "thread/queue/list", Object{"threadId": t, "limit": 100})
		if e == nil {
			for _, v := range array(queue["data"]) {
				confirmed[str(object(v)["clientUserMessageId"])] = true
			}
		}
		for _, row := range uncertain {
			if confirmed[row.client] && finish(s.db.db, row.id, "unknown", "done") == nil {
				s.queueChanged(t)
			}
		}
		return
	}
	rows, err = load(s.db.db, t)
	if err != nil || len(rows) == 0 {
		return
	}
	if rows[0].state != "waiting" {
		return
	}
	meta, err := s.engine.Call(ctx, "thread/read", Object{"threadId": t, "includeTurns": false})
	if err != nil {
		return
	}
	thread := object(meta["thread"])
	if str(thread["id"]) != t || thread["archived"] == true {
		return
	}
	status := str(object(thread["status"])["type"])
	if status == "notLoaded" {
		meta, err = s.engine.Call(ctx, "thread/resume", Object{"threadId": t, "excludeTurns": true})
		if err != nil {
			return
		}
		thread = object(meta["thread"])
		if str(thread["id"]) != t || thread["archived"] == true {
			return
		}
		status = str(object(thread["status"])["type"])
	}
	if status != "idle" {
		return
	}
	q, err := s.engine.Call(ctx, "thread/queue/list", Object{"threadId": t, "limit": 1})
	external, valid := q["data"].([]any)
	if err != nil || !valid || len(external) != 0 || str(q["nextCursor"]) != "" || ctx.Err() != nil {
		return
	}
	_, _ = s.dispatch(ctx, t, nil)
}

// Watch the tail, not only the turn ID. A dropped final delta can otherwise
// leave an unchanged turn permanently stale. No phone is needed to drain queues.
func (s *Server) Work(ctx context.Context) {
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		queued, err := s.db.pendingThreads()
		if err != nil {
			continue
		}
		targets := map[string]bool{}
		for _, t := range queued {
			targets[t] = false
		}
		s.mu.Lock()
		for _, t := range s.peers {
			if t != "" {
				targets[t] = true
			}
		}
		for t, watch := range targets {
			if s.active[t] || len(s.active) >= 12 {
				continue
			}
			s.active[t] = true
			go func() {
				deadline, cancel := context.WithTimeout(ctx, 15*time.Second)
				defer cancel()
				s.poll(deadline, t, watch)
				s.mu.Lock()
				delete(s.active, t)
				s.mu.Unlock()
			}()
		}
		s.mu.Unlock()
	}
}

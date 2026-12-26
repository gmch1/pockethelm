package host

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"hash/fnv"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	Version        = 1
	maxFileBytes   = 20 << 20
	maxChunkBytes  = 512 << 10
	maxWriteBase64 = 16 << 20
	maxPending     = 64
)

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

var readOnlyMethods = func() map[string]bool {
	ro := map[string]bool{}
	for _, m := range strings.Fields(`
 account/rateLimits/read model/list skills/list fs/getMetadata fs/readDirectory fs/readFile
 thread/list thread/search thread/read thread/items/list thread/items/read thread/turns/list
 thread/queue/list host/blockedQueues host/fileInfo host/readFileChunk
 `) {
		ro[m] = true
	}
	return ro
}()

type peerState struct {
	thread   string
	followed bool
}

type headState struct {
	seq   int64
	stamp []byte
}

type Server struct {
	media        mediaStore
	db           *Store
	engine       Engine
	mu           sync.Mutex
	peers        map[*peer]*peerState
	pending      map[string]Object
	pendingOrder []string
	answering    map[string]bool
	heads        map[string]headState
	threadEpoch  map[string]uint64
	locks        [64]sync.Mutex
	active       map[string]bool
}

func New(db *Store, engine Engine) *Server {
	return &Server{
		db:          db,
		engine:      engine,
		peers:       map[*peer]*peerState{},
		pending:     map[string]Object{},
		answering:   map[string]bool{},
		heads:       map[string]headState{},
		threadEpoch: map[string]uint64{},
		active:      map[string]bool{},
	}
}

type peer struct {
	conn net.Conn
	resp chan []byte
	out  chan []byte
	done chan struct{}
	once sync.Once
}

func (c *peer) close() { c.once.Do(func() { close(c.done); c.conn.Close() }) }

func (c *peer) pushResp(msg Object) {
	b := encode(msg)
	if len(b) > MaxFrame {
		c.close()
		return
	}
	frame := append(b, '\n')
	select {
	case c.resp <- frame:
	case <-c.done:
	default:
		timer := time.NewTimer(5 * time.Second)
		defer timer.Stop()
		select {
		case c.resp <- frame:
		case <-c.done:
		case <-timer.C:
			c.close()
		}
	}
}

func (c *peer) pushRawEvent(frame []byte, droppable bool) {
	if len(frame)-1 > MaxFrame {
		c.close()
		return
	}
	select {
	case c.out <- frame:
	case <-c.done:
	default:
		if !droppable {
			c.close()
		}
	}
}

func (c *peer) writeFrame(data []byte) error {
	timeout := 15 * time.Second
	if scaled := time.Duration(len(data)/(32*1024)) * time.Second; scaled > timeout {
		timeout = scaled
	}
	if timeout > 90*time.Second {
		timeout = 90 * time.Second
	}
	_ = c.conn.SetWriteDeadline(time.Now().Add(timeout))
	_, err := c.conn.Write(data)
	return err
}

func (c *peer) write() {
	defer c.close()
	for {
		// Always prioritize RPC responses over streaming notifications.
		select {
		case <-c.done:
			return
		case data := <-c.resp:
			if c.writeFrame(data) != nil {
				return
			}
			continue
		default:
		}
		select {
		case <-c.done:
			return
		case data := <-c.resp:
			if c.writeFrame(data) != nil {
				return
			}
		case data := <-c.out:
			if c.writeFrame(data) != nil {
				return
			}
		}
	}
}

func (s *Server) deletePendingLocked(key string) {
	delete(s.pending, key)
	delete(s.answering, key)
	for i, k := range s.pendingOrder {
		if k == key {
			s.pendingOrder = append(s.pendingOrder[:i], s.pendingOrder[i+1:]...)
			break
		}
	}
}

// A request already shown to a phone must remain answerable until resolved.
func (s *Server) addPendingLocked(key string, msg Object) bool {
	if _, exists := s.pending[key]; !exists {
		if len(s.pendingOrder) >= maxPending {
			return false
		}
		s.pendingOrder = append(s.pendingOrder, key)
	}
	s.pending[key] = msg
	return true
}

func (s *Server) observeHead(t string, window Object) (int64, bool) {
	stamp := signature("head", window)
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := s.heads[t]
	if bytes.Equal(prev.stamp, stamp) {
		return prev.seq, false
	}
	next := headState{seq: prev.seq + 1, stamp: stamp}
	s.heads[t] = next
	if len(s.heads) > 512 {
		watched := map[string]bool{t: true}
		for _, st := range s.peers {
			if st.thread != "" {
				watched[st.thread] = true
			}
		}
		for k := range s.heads {
			if !watched[k] {
				delete(s.heads, k)
				break
			}
		}
	}
	return next.seq, true
}

// Expose engine requests to all attached phones. The first answer consumes
// the request. The native connection generation is the lifetime of this Server.
func (s *Server) Notify(msg Object) {
	method, p := str(msg["method"]), object(msg["params"])
	threadId := str(p["threadId"])
	isRequest := msg["id"] != nil
	if !isRequest && (method == "item/started" || method == "item/updated" || method == "item/completed") {
		msg = stripNotifyMedia(msg)
	}
	raw := append(encode(msg), '\n')
	itemScoped := !isRequest && threadId != "" && strings.HasPrefix(method, "item/")
	droppable := itemScoped && (strings.HasSuffix(method, "/delta") || strings.HasSuffix(method, "Delta") || strings.HasSuffix(method, "/progress"))

	// Encode outside s.mu, but perform non-blocking enqueue under s.mu so causal
	// order (e.g. request before serverRequest/resolved) is strictly preserved.
	s.mu.Lock()
	if isRequest && !s.addPendingLocked(string(encode(msg["id"])), msg) {
		s.mu.Unlock()
		// Never publish an unanswerable card or grant permission implicitly.
		if err := s.engine.Respond(Object{"id": msg["id"], "error": &Rejection{
			Code: -32000, Message: "等待处理的请求过多，请先处理已有请求",
		}}); err != nil {
			log.Print("pockethelmd: could not return request capacity error")
		}
		return
	}
	if method == "serverRequest/resolved" {
		s.deletePendingLocked(string(encode(p["requestId"])))
	}
	if method == "turn/completed" || method == "turn/failed" || method == "turn/aborted" {
		turn := str(object(p["turn"])["id"])
		if turn == "" {
			turn = str(p["turnId"])
		}
		for key, event := range s.pending {
			q := object(event["params"])
			if turn != "" && str(q["turnId"]) == turn && str(q["threadId"]) == threadId {
				s.deletePendingLocked(key)
			}
		}
	}
	if (method == "thread/closed" || method == "thread/archived") && threadId != "" {
		for key, event := range s.pending {
			q := object(event["params"])
			if str(q["threadId"]) == threadId {
				s.deletePendingLocked(key)
			}
		}
	}
	for c, st := range s.peers {
		if itemScoped && st.followed && st.thread != threadId {
			continue
		}
		c.pushRawEvent(raw, droppable)
	}
	s.mu.Unlock()
}

func (s *Server) answer(msg Object) {
	k := string(encode(msg["id"]))
	s.mu.Lock()
	req := s.pending[k]
	if req == nil || s.answering[k] {
		s.mu.Unlock()
		return
	}
	s.answering[k] = true
	s.mu.Unlock()

	reply := Object{"id": req["id"]}
	if msg["error"] != nil {
		reply["error"] = msg["error"]
	} else {
		reply["result"] = msg["result"]
	}
	if err := s.engine.Respond(reply); err != nil {
		s.mu.Lock()
		delete(s.answering, k)
		s.mu.Unlock()
		return
	}
	s.mu.Lock()
	s.deletePendingLocked(k)
	s.mu.Unlock()
	s.Notify(Object{"method": "serverRequest/resolved", "params": Object{"requestId": req["id"], "threadId": object(req["params"])["threadId"]}})
}

func (s *Server) Serve(ctx context.Context, conn net.Conn) {
	c := &peer{conn: conn, resp: make(chan []byte, 64), out: make(chan []byte, 256), done: make(chan struct{})}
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
			if method == "media.open" {
				s.serveMedia(ctx, conn)
				return
			}
			if method != "initialize" || id == nil {
				return
			}
			c.pushResp(Object{"id": id, "result": Object{
				"userAgent":    "PocketHelm Host v1",
				"pockethelm":   Version,
				"capabilities": Object{"chunkedFileRead": true, "compactHistory": true, "binaryMedia": 1, "documentUpload": 1, "blockedQueues": true},
			}})
			ready = true
			s.mu.Lock()
			s.peers[c] = &peerState{}
			for _, k := range s.pendingOrder {
				if r := s.pending[k]; r != nil {
					c.pushRawEvent(append(encode(r), '\n'), false)
				}
			}
			s.mu.Unlock()
			continue
		}
		_, hasResult := m["result"]
		_, hasError := m["error"]
		if method == "" && id != nil && (hasResult || hasError) {
			select {
			case slots <- struct{}{}:
				go func(msg Object) {
					defer func() { <-slots }()
					s.answer(msg)
				}(m)
			case <-ctx.Done():
				return
			case <-c.done:
				return
			}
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
			t := str(p["threadId"])
			s.mu.Lock()
			if st := s.peers[c]; st != nil {
				st.thread = t
				st.followed = true
			}
			s.mu.Unlock()
			c.pushResp(Object{"id": id, "result": Object{"watching": t}})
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
				if errors.As(err, &refused) {
					c.pushResp(Object{"id": id, "error": refused})
					return
				}
				if readOnlyMethods[method] {
					c.pushResp(Object{"id": id, "error": &Rejection{Code: -32000, Message: err.Error()}})
					return
				}
				// Native clients distinguish a definite rejection from an unknown write
				// outcome by transport closure. Never convert a timeout to a rejection.
				c.close()
				return
			}
			if result == nil {
				result = Object{}
			}
			c.pushResp(Object{"id": id, "result": result})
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

var managedUploadRe = regexp.MustCompile(`^/tmp/pockethelm-img-[A-Za-z0-9._-]+\.(jpg|jpeg|png|webp)$`)

func isManagedUploadPath(path string) bool {
	if !managedUploadRe.MatchString(path) {
		return false
	}
	clean := filepath.Clean(path)
	return clean == path && filepath.Dir(clean) == "/tmp"
}

func openHostFile(path string, allowedRoots []string) (*os.File, os.FileInfo, error) {
	if path == "" || !filepath.IsAbs(path) || strings.ContainsRune(path, 0) {
		return nil, nil, reject("文件路径无效")
	}
	clean := filepath.Clean(path)
	if clean != path || clean == "/" {
		return nil, nil, reject("文件路径无效")
	}
	if len(allowedRoots) == 0 {
		return nil, nil, reject("缺少允许的输出目录")
	}
	linfo, err := os.Lstat(clean)
	if err != nil {
		return nil, nil, reject("文件不存在或不可读取")
	}
	if linfo.Mode()&os.ModeSymlink != 0 {
		return nil, nil, reject("不允许直接读取符号链接文件")
	}
	realPath, err := filepath.EvalSymlinks(clean)
	if err != nil {
		return nil, nil, reject("文件不可读取")
	}
	for _, root := range allowedRoots {
		if root == "" || !filepath.IsAbs(root) || strings.ContainsRune(root, 0) {
			continue
		}
		cleanRoot := filepath.Clean(root)
		if cleanRoot == "/" {
			continue
		}
		realRoot, e := filepath.EvalSymlinks(cleanRoot)
		if e != nil || realRoot == "/" {
			continue
		}
		rel, e := filepath.Rel(realRoot, realPath)
		if e != nil || rel == "." || rel == ".." || strings.HasPrefix(rel, ".."+string(os.PathSeparator)) {
			continue
		}
		r, e := os.OpenRoot(realRoot)
		if e != nil {
			continue
		}
		f, e := r.OpenFile(rel, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
		_ = r.Close()
		if e != nil {
			return nil, nil, reject("文件不可读取或包含符号链接")
		}
		info, e := f.Stat()
		if e != nil || !info.Mode().IsRegular() {
			_ = f.Close()
			return nil, nil, reject("文件已移动或不是普通文件")
		}
		return f, info, nil
	}
	return nil, nil, reject("文件不在允许的输出目录")
}

func parseInt64(v any) (int64, bool) {
	switch n := v.(type) {
	case json.Number:
		v, err := n.Int64()
		return v, err == nil
	case float64:
		return int64(n), true
	case int:
		return int64(n), true
	case int64:
		return n, true
	default:
		return 0, false
	}
}

func stringList(v any) []string {
	arr := array(v)
	if len(arr) == 0 {
		return nil
	}
	out := make([]string, 0, len(arr))
	for _, item := range arr {
		if s := str(item); s != "" {
			out = append(out, s)
		}
	}
	return out
}

func (s *Server) route(ctx context.Context, m string, p Object) (Object, error) {
	switch m {
	case "host/blockedQueues":
		ids, err := s.db.threads("SELECT DISTINCT thread FROM inbox WHERE state IN ('paused','unknown')")
		return Object{"threads": ids}, err
	case "host/fileInfo":
		path := str(p["path"])
		f, info, err := openHostFile(path, stringList(p["allowedRoots"]))
		if err != nil {
			return nil, err
		}
		_ = f.Close()
		return Object{
			"path":         path,
			"isFile":       true,
			"isSymlink":    false,
			"sizeBytes":    info.Size(),
			"modifiedAtMs": info.ModTime().UnixMilli(),
			"mediaStamp":   mediaStamp(info),
		}, nil
	case "host/readFileChunk":
		path := str(p["path"])
		f, info, err := openHostFile(path, stringList(p["allowedRoots"]))
		if err != nil {
			return nil, err
		}
		defer f.Close()
		if info.Size() > maxFileBytes {
			return nil, reject("文件超过 20 MiB，无法直接读取")
		}
		var offset int64
		if p["offset"] != nil {
			var ok bool
			offset, ok = parseInt64(p["offset"])
			if !ok || offset < 0 {
				return nil, reject("读取偏移无效")
			}
		}
		limit, ok := parseInt64(p["limit"])
		if !ok || limit <= 0 || limit > maxChunkBytes {
			limit = maxChunkBytes
		}
		buf := make([]byte, limit)
		n, readErr := f.ReadAt(buf, offset)
		if readErr != nil && !errors.Is(readErr, io.EOF) {
			return nil, reject("读取文件失败")
		}
		eof := errors.Is(readErr, io.EOF) || offset+int64(n) >= info.Size()
		return Object{
			"dataBase64":   base64.StdEncoding.EncodeToString(buf[:n]),
			"bytesRead":    n,
			"sizeBytes":    info.Size(),
			"modifiedAtMs": info.ModTime().UnixMilli(),
			"eof":          eof,
		}, nil
	case "fs/readFile":
		path := str(p["path"])
		if path == "" || !filepath.IsAbs(path) || strings.ContainsRune(path, 0) || filepath.Clean(path) != path {
			return nil, reject("文件路径无效")
		}
		if info, err := os.Lstat(path); err == nil {
			if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
				return nil, reject("文件不是可读取的普通文件")
			}
			if info.Size() > maxFileBytes {
				return nil, reject("文件超过 20 MiB，无法直接读取")
			}
		} else if !errors.Is(err, os.ErrNotExist) {
			return nil, reject("文件不可读取")
		}
		return s.engine.Call(ctx, m, p)
	case "fs/writeFile":
		path := str(p["path"])
		if !isManagedUploadPath(path) {
			return nil, reject("不允许写入此路径")
		}
		if info, err := os.Lstat(path); err == nil && (info.Mode()&os.ModeSymlink != 0 || info.IsDir()) {
			return nil, reject("目标路径不可写入")
		}
		if len(str(p["dataBase64"])) > maxWriteBase64 {
			return nil, reject("上传文件超过大小限制")
		}
		return s.engine.Call(ctx, m, p)
	case "thread/items/list":
		compact, _ := p["pockethelmCompact"].(bool)
		upstream := p
		if _, has := p["pockethelmCompact"]; has {
			upstream = cloneObject(p)
			delete(upstream, "pockethelmCompact")
		}
		res, err := s.engine.Call(ctx, m, upstream)
		if err != nil {
			return nil, err
		}
		if compact {
			return compactListResult(res), nil
		}
		return stripListMedia(res), nil
	case "thread/items/read":
		res, err := s.engine.Call(ctx, m, p)
		if err != nil {
			return nil, err
		}
		return stripListMedia(res), nil
	case "fs/remove":
		path := str(p["path"])
		if !isManagedUploadPath(path) {
			return nil, reject("不允许删除此路径")
		}
		if info, err := os.Lstat(path); err == nil && (info.Mode()&os.ModeSymlink != 0 || info.IsDir()) {
			return nil, reject("目标路径不可删除")
		}
		return s.engine.Call(ctx, m, Object{"path": path, "force": true})
	}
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
		// A suspended daemon has no native queue to inspect. Confirm that
		// state before falling back, never hide an active engine's read error.
		if err != nil && str(p["cursor"]) == "" && ctx.Err() == nil {
			meta, readErr := s.engine.Call(ctx, "thread/read", Object{"threadId": t, "includeTurns": false})
			thread := object(meta["thread"])
			if readErr == nil && str(thread["id"]) == t && str(object(thread["status"])["type"]) == "notLoaded" {
				native, err = Object{"data": []any{}}, nil
			}
		}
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
	s.bumpThreadEpoch(t)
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
		// Keep the durable pause on lost replies. The thread lock spans both
		// transactions, but no database transaction spans the engine call.
		paused, err := s.db.pauseWaiting(t)
		if err != nil {
			return nil, err
		}
		defer s.queueChanged(t)
		result, err := s.engine.Call(ctx, m, p)
		var refused *Rejection
		if errors.As(err, &refused) {
			if restoreErr := s.db.restoreWaiting(paused); restoreErr != nil {
				return nil, reject("停止被拒绝，队列恢复失败，请检查待发送消息")
			}
		}
		return result, err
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

// Older engines may acknowledge a duplicate using only the queue ID.
// A supplied object must identify this message and agree with the outer ID.
func matchesQueueReceipt(result Object, client string) bool {
	outer, hasOuter := result["queuedSubmissionId"]
	raw, hasRow := result["queuedSubmission"]
	if !hasRow {
		return strings.TrimSpace(str(outer)) != ""
	}
	row := object(raw)
	id := str(row["id"])
	return strings.TrimSpace(id) != "" && str(row["clientUserMessageId"]) == client &&
		(!hasOuter || outer == id)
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
			p == nil && matchesQueueReceipt(result, row.client) {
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

func (s *Server) confirmUncertain(ctx context.Context, t string, head Object, uncertain []entry) map[string]bool {
	needed := map[string]bool{}
	for _, row := range uncertain {
		needed[row.client] = true
	}
	confirmed := map[string]bool{}
	collectItems := func(page Object) {
		for _, v := range array(page["data"]) {
			item := object(object(v)["item"])
			if str(item["type"]) == "userMessage" {
				if cid := str(item["clientId"]); needed[cid] {
					confirmed[cid] = true
				}
			}
		}
	}
	collectItems(head)
	if len(confirmed) < len(needed) {
		if queue, e := s.engine.Call(ctx, "thread/queue/list", Object{"threadId": t, "limit": 100}); e == nil {
			for _, v := range array(queue["data"]) {
				if cid := str(object(v)["clientUserMessageId"]); needed[cid] {
					confirmed[cid] = true
				}
			}
		}
	}
	// If fast replies pushed the user message past the latest 8 items, scan up to 4 pages.
	cursor := str(head["nextCursor"])
	seenCursors := map[string]bool{}
	for page := 0; page < 4 && len(confirmed) < len(needed) && cursor != "" && !seenCursors[cursor] && ctx.Err() == nil; page++ {
		seenCursors[cursor] = true
		nextPage, err := s.engine.Call(ctx, "thread/items/list", Object{"threadId": t, "limit": 100, "sortDirection": "desc", "cursor": cursor})
		if err != nil {
			break
		}
		collectItems(nextPage)
		cursor = str(nextPage["nextCursor"])
	}
	return confirmed
}

func (s *Server) poll(ctx context.Context, t string, watch bool) {
	// Never block an interactive write behind a read-only refresh or status probes.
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
		if err == nil {
			head = stripListMedia(head)
		}
		if err == nil && watch {
			seq, changed := s.observeHead(t, Object{"data": head["data"]})
			if changed {
				s.Notify(Object{"method": "host/changed", "params": Object{"threadId": t, "seq": seq}})
			}
		}
	}
	if len(rows) == 0 || ctx.Err() != nil {
		return
	}
	if len(uncertain) > 0 {
		confirmed := s.confirmUncertain(ctx, t, head, uncertain)
		if len(confirmed) == 0 || ctx.Err() != nil {
			return
		}
		unlock := s.lock(t)
		defer unlock()
		for _, row := range uncertain {
			if confirmed[row.client] && finish(s.db.db, row.id, "unknown", "done") == nil {
				s.queueChanged(t)
			}
		}
		return
	}
	if rows[0].state != "waiting" {
		return
	}
	firstId := rows[0].id
	epochBefore := s.getThreadEpoch(t)
	// Run read-only thread/queue probes outside s.lock(t) so user interrupt/steer are never blocked.
	meta, err := s.engine.Call(ctx, "thread/read", Object{"threadId": t, "includeTurns": false})
	if err != nil {
		return
	}
	thread := object(meta["thread"])
	if str(thread["id"]) != t || thread["archived"] == true {
		return
	}
	status := str(object(thread["status"])["type"])
	if status != "idle" && status != "notLoaded" {
		return
	}
	if status == "idle" {
		q, err := s.engine.Call(ctx, "thread/queue/list", Object{"threadId": t, "limit": 1})
		external, valid := q["data"].([]any)
		if err != nil || !valid || len(external) != 0 || str(q["nextCursor"]) != "" || ctx.Err() != nil {
			return
		}
	}
	unlock := s.lock(t)
	defer unlock()
	if ctx.Err() != nil || s.getThreadEpoch(t) != epochBefore {
		return
	}
	fresh, err := load(s.db.db, t)
	if err != nil || len(fresh) == 0 || fresh[0].id != firstId || fresh[0].state != "waiting" {
		return
	}
	if status == "notLoaded" {
		meta, err = s.engine.Call(ctx, "thread/resume", Object{"threadId": t, "excludeTurns": true})
		if err != nil {
			return
		}
		thread = object(meta["thread"])
		if str(thread["id"]) != t || thread["archived"] == true || str(object(thread["status"])["type"]) != "idle" {
			return
		}
		q, err := s.engine.Call(ctx, "thread/queue/list", Object{"threadId": t, "limit": 1})
		external, valid := q["data"].([]any)
		if err != nil || !valid || len(external) != 0 || str(q["nextCursor"]) != "" || ctx.Err() != nil {
			return
		}
	}
	_, _ = s.dispatch(ctx, t, nil)
}

func (s *Server) bumpThreadEpoch(t string) {
	s.mu.Lock()
	s.threadEpoch[t]++
	s.mu.Unlock()
}

func (s *Server) getThreadEpoch(t string) uint64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.threadEpoch[t]
}

// Watch the tail, not only the turn ID. A dropped final delta can otherwise
// leave an unchanged turn permanently stale. No phone is needed to drain queues.
func (s *Server) Work(ctx context.Context) {
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	ticks := 0
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		ticks++
		if ticks%200 == 0 {
			s.db.Prune()
			pruneDocuments()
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
		for _, st := range s.peers {
			if st.thread != "" {
				targets[st.thread] = true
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

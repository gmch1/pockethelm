// Package host owns one Codex connection across short-lived phone connections.
package host

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
)

const (
	MaxFrame       = 32 << 20
	MaxEngineFrame = 128 << 20
)

type Object map[string]any

func decode(data []byte) (Object, error) {
	var o Object
	d := json.NewDecoder(bytes.NewReader(data))
	d.UseNumber()
	if err := d.Decode(&o); err != nil || o == nil {
		return nil, errors.New("消息格式不正确")
	}
	var trailing any
	if err := d.Decode(&trailing); err != io.EOF {
		return nil, errors.New("消息格式不正确")
	}
	return o, nil
}
func str(v any) string { s, _ := v.(string); return s }
func object(v any) Object {
	switch v := v.(type) {
	case Object:
		return v
	case map[string]any:
		return v
	}
	return nil
}
func array(v any) []any   { a, _ := v.([]any); return a }
func encode(v any) []byte { b, _ := json.Marshal(v); return b }

type Rejection struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

func (e *Rejection) Error() string { return e.Message }
func reject(msg string) error      { return &Rejection{-32602, msg} }

var errLost = errors.New("与 Codex 的连接已断开，请先查看最新消息")

type Engine interface {
	Call(context.Context, string, Object) (Object, error)
	Respond(Object) error
}

type Codex struct {
	socket  *websocket.Conn
	mu      sync.Mutex
	writes  sync.Mutex
	next    atomic.Uint64
	waiting map[string]pendingCall
	done    chan struct{}
}

// The CLI proxy speaks WebSocket frames on its stdin/stdout. No TCP listener.
func OpenCodex(ctx context.Context, bin string) (*Codex, error) {
	startCtx, cancelStart := context.WithTimeout(ctx, 30*time.Second)
	defer cancelStart()
	if err := exec.CommandContext(startCtx, bin, "app-server", "daemon", "start").Run(); err != nil {
		return nil, fmt.Errorf("启动 Codex 失败: %w", err)
	}
	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM|syscall.SOCK_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	local, child := os.NewFile(uintptr(fds[0]), "local"), os.NewFile(uintptr(fds[1]), "proxy")
	defer child.Close()
	client, err := net.FileConn(local)
	local.Close()
	if err != nil {
		return nil, err
	}
	cmd := exec.CommandContext(ctx, bin, "app-server", "proxy")
	cmd.Stdin = child
	cmd.Stdout = child
	if err := cmd.Start(); err != nil {
		client.Close()
		return nil, err
	}
	go cmd.Wait()
	dialer := websocket.Dialer{HandshakeTimeout: 10 * time.Second, NetDialContext: func(context.Context, string, string) (net.Conn, error) { return client, nil }}
	ws, _, err := dialer.DialContext(ctx, "ws://localhost/", nil)
	if err != nil {
		client.Close()
		_ = cmd.Process.Kill()
		return nil, err
	}
	ws.SetReadLimit(MaxEngineFrame)
	c := &Codex{socket: ws, waiting: map[string]pendingCall{}, done: make(chan struct{})}
	go func() {
		select {
		case <-ctx.Done():
		case <-c.done:
		}
		client.Close()
		_ = cmd.Process.Kill()
	}()
	return c, nil
}

func (c *Codex) Run(notify func(Object)) {
	defer close(c.done)
	badFrames := 0
	for {
		_, data, err := c.socket.ReadMessage()
		if err != nil {
			return
		}
		msg, err := decode(data)
		if err != nil {
			badFrames++
			fmt.Fprintf(os.Stderr, "pockethelmd: ignoring malformed codex frame (%d): %v\n", badFrames, err)
			if badFrames >= 5 {
				return
			}
			continue
		}
		badFrames = 0
		if str(msg["method"]) != "" {
			notify(msg)
			continue
		}
		id := str(msg["id"])
		c.mu.Lock()
		pending := c.waiting[id]
		c.mu.Unlock()
		if pending.reply != nil {
			if pending.reserve != nil {
				pending.reserve()
			}
			select {
			case pending.reply <- msg:
			default:
			}
		}
	}
}

type pendingCall struct {
	reply   chan Object
	reserve func()
}

func (c *Codex) Respond(msg Object) error { return c.write(context.Background(), msg) }
func (c *Codex) write(ctx context.Context, msg Object) error {
	c.writes.Lock()
	defer c.writes.Unlock()
	if ctx.Err() != nil {
		return reject("请求已过期，未发出")
	}
	deadline := time.Now().Add(20 * time.Second)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	c.socket.SetWriteDeadline(deadline)
	return c.socket.WriteJSON(msg)
}
func (c *Codex) Call(ctx context.Context, method string, params Object) (Object, error) {
	id := fmt.Sprintf("host-%d", c.next.Add(1))
	ch := make(chan Object, 1)
	c.mu.Lock()
	reserve, _ := ctx.Value(reserveKey{}).(func())
	c.waiting[id] = pendingCall{ch, reserve}
	c.mu.Unlock()
	defer func() { c.mu.Lock(); delete(c.waiting, id); c.mu.Unlock() }()
	if err := ctx.Err(); err != nil {
		return nil, reject("请求已过期，未发出")
	}
	if err := c.write(ctx, Object{"id": id, "method": method, "params": params}); err != nil {
		var refused *Rejection
		if errors.As(err, &refused) {
			return nil, err
		}
		return nil, errLost
	}
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-c.done:
		return nil, errLost
	case msg := <-ch:
		if e := object(msg["error"]); e != nil {
			var rejected Rejection
			if json.Unmarshal(encode(e), &rejected) != nil {
				return nil, errLost
			}
			return nil, &rejected
		}
		if _, ok := msg["result"]; !ok {
			return nil, errLost
		}
		return object(msg["result"]), nil
	}
}
func (c *Codex) Initialize(ctx context.Context) (Object, error) {
	result, err := c.Call(ctx, "initialize", Object{"clientInfo": Object{"name": "pockethelm_host", "version": "1.0.0"}, "capabilities": Object{"experimentalApi": true}})
	if err != nil {
		return nil, err
	}
	return result, c.Respond(Object{"method": "initialized"})
}

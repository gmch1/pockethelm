package host

import (
	"context"
	"net"
	"sync"
	"time"
)

// A frame can reserve its place before expensive history projection completes.
type frame struct {
	data  []byte
	ready <-chan []byte
}
type peer struct {
	conn net.Conn
	out  chan frame
	done chan struct{}
	once sync.Once
}

func newPeer(conn net.Conn) *peer {
	return &peer{conn: conn, out: make(chan frame, 320), done: make(chan struct{})}
}
func (c *peer) close() { c.once.Do(func() { close(c.done); c.conn.Close() }) }
func (c *peer) enqueue(f frame) {
	select {
	case c.out <- f:
	case <-c.done:
	default:
		// Never silently drop events. Only this slow peer reconnects and reads a fresh snapshot.
		c.close()
	}
}
func (c *peer) pushResp(msg Object) { c.pushRawEvent(append(encode(msg), '\n')) }
func (c *peer) pushRawEvent(data []byte) {
	if len(data)-1 > MaxFrame {
		c.close()
		return
	}
	c.enqueue(frame{data: data})
}

type reserveKey struct{}

// The Codex reader reserves synchronously, before consuming any later event.
// No client I/O or snapshot encoding runs on that shared goroutine.
func (c *peer) orderedReply(ctx context.Context) (context.Context, func(Object)) {
	slot := make(chan []byte, 1)
	reserve := sync.OnceFunc(func() { c.enqueue(frame{ready: slot}) })
	return context.WithValue(ctx, reserveKey{}, reserve), func(msg Object) {
		reserve()
		slot <- append(encode(msg), '\n')
	}
}
func (c *peer) write() {
	defer c.close()
	for {
		select {
		case <-c.done:
			return
		case f := <-c.out:
			if f.ready != nil {
				select {
				case <-c.done:
					return
				case f.data = <-f.ready:
				}
			}
			if len(f.data)-1 > MaxFrame || c.writeFrame(f.data) != nil {
				return
			}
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

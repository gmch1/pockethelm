package host

import (
	"bufio"
	"bytes"
	"container/list"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	_ "image/gif"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net"
	"os"
	"sync"
	"syscall"
	"time"

	"github.com/gen2brain/webp"
	"golang.org/x/image/draw"
)

const mediaChunk = 32 << 10
const maxUpload = 8 << 20

// The SSH exec entry stays the same. Only a fresh connection may switch to
// binary mode. No notifications or approvals are ever registered on this peer.
// Wait for PHM1 before writing any header. Each request is a JSON line followed
// by upload bytes, each reply is a big-endian int32 length + bytes (-1: error).
type mediaRequest struct {
	Op       string
	Path     string
	Root     string
	Size     int64
	Modified int64
	Stamp    string
	Offset   int64
	Side     int
	Digest   string
}

func (s *Server) serveMedia(ctx context.Context, c net.Conn) {
	if _, err := io.WriteString(c, "PHM1\n"); err != nil {
		return
	}
	in := bufio.NewReaderSize(c, 16384)
	for {
		c.SetReadDeadline(time.Now().Add(5 * time.Minute))
		line, err := in.ReadSlice('\n')
		var req mediaRequest
		if err != nil || json.Unmarshal(line, &req) != nil {
			return
		}
		var data []byte
		if req.Op == "document" {
			if req.Size <= 0 || req.Size > maxUpload || !documentName.MatchString(req.Path) {
				return
			}
			c.SetReadDeadline(time.Now().Add(90 * time.Second))
			data, err = receiveDocument(in, req)
			if err != nil {
				return
			}
		} else if req.Op == "upload" {
			if !isManagedUploadPath(req.Path) || req.Size <= 0 || req.Size > maxUpload {
				return
			}
			c.SetReadDeadline(time.Now().Add(90 * time.Second))
			buf := make([]byte, int(req.Size))
			if _, err = io.ReadFull(in, buf); err != nil {
				return
			}
			call, cancel := context.WithTimeout(ctx, 45*time.Second)
			_, err = s.route(call, "fs/writeFile", Object{"path": req.Path, "dataBase64": base64.StdEncoding.EncodeToString(buf)})
			cancel()
		} else if req.Op == "read" {
			data, err = s.media.read(req)
		} else {
			return
		}
		c.SetWriteDeadline(time.Now().Add(30 * time.Second))
		n := int32(len(data))
		if err != nil {
			n = -1
			data = nil
		}
		if binary.Write(c, binary.BigEndian, n) != nil {
			return
		}
		if len(data) > 0 {
			if _, err = c.Write(data); err != nil {
				return
			}
		}
	}
}

var errMedia = errors.New("media unavailable")

// Bound decoding to one image at a time, including requests from different phones.
// Thumbnails are immutable while a reader holds the returned slice.
type mediaStore struct {
	mu    sync.Mutex
	lru   list.List
	bytes int
}
type preview struct {
	key  string
	data []byte
}

// Include inode and change time to distinguish replacements with preserved mtime.
func mediaStamp(info os.FileInfo) string {
	stat := info.Sys().(*syscall.Stat_t)
	return fmt.Sprintf("%d:%d:%d:%d:%d", stat.Dev, stat.Ino, stat.Ctim.Sec, stat.Ctim.Nsec, info.ModTime().UnixNano())
}

func (m *mediaStore) read(req mediaRequest) ([]byte, error) {
	if req.Size < 0 || req.Size > maxFileBytes || req.Offset < 0 || req.Offset > maxFileBytes {
		return nil, errMedia
	}
	f, info, err := openHostFile(req.Path, []string{req.Root})
	if err != nil {
		return nil, err
	}
	defer f.Close()
	if info.Size() != req.Size || info.ModTime().UnixMilli() != req.Modified || (req.Stamp != "" && mediaStamp(info) != req.Stamp) {
		return nil, errMedia
	}
	if req.Side == 0 {
		if req.Offset > info.Size() {
			return nil, errMedia
		}
		b := make([]byte, min(int64(mediaChunk), info.Size()-req.Offset))
		_, err = f.ReadAt(b, req.Offset)
		return b, err
	}
	if req.Side != 384 && req.Side != 768 && req.Side != 1600 {
		return nil, errMedia
	}
	data, err := m.thumbnail(f, info, req)
	if err != nil || req.Offset > int64(len(data)) {
		return nil, errMedia
	}
	return data[req.Offset:min(req.Offset+mediaChunk, int64(len(data)))], nil
}

func (m *mediaStore) thumbnail(f *os.File, info os.FileInfo, req mediaRequest) ([]byte, error) {
	key := fmt.Sprintf("%d:%d:%s:%s:%s", req.Side, info.Size(), mediaStamp(info), req.Digest, req.Path)
	m.mu.Lock()
	defer m.mu.Unlock()
	for e := m.lru.Front(); e != nil; e = e.Next() {
		cached := e.Value.(preview)
		if cached.key == key {
			m.lru.MoveToFront(e)
			return cached.data, nil
		}
	}
	raw, err := io.ReadAll(io.LimitReader(f, maxFileBytes+1))
	if err != nil || int64(len(raw)) != info.Size() {
		return nil, errMedia
	}
	if req.Digest != "" {
		sum := sha256.Sum256(raw)
		if hex.EncodeToString(sum[:]) != req.Digest {
			return nil, errMedia
		}
	}
	cfg, _, err := image.DecodeConfig(bytes.NewReader(raw))
	if err != nil || cfg.Width < 1 || cfg.Height < 1 || cfg.Width > 32768 || cfg.Height > 32768 || int64(cfg.Width)*int64(cfg.Height) > 32000000 {
		return nil, errMedia
	}
	src, _, err := image.Decode(bytes.NewReader(raw))
	if err != nil {
		return nil, errMedia
	}
	scale := max(req.Side, cfg.Width, cfg.Height)
	w, h := max(1, cfg.Width*req.Side/scale), max(1, cfg.Height*req.Side/scale)
	dst := image.NewNRGBA(image.Rect(0, 0, w, h))
	draw.ApproxBiLinear.Scale(dst, dst.Bounds(), src, src.Bounds(), draw.Src, nil)
	var out bytes.Buffer
	if err := webp.Encode(&out, dst, webp.Options{Quality: 80, Method: 3}); err != nil {
		return nil, err
	}
	data := out.Bytes()
	m.lru.PushFront(preview{key, data})
	m.bytes += len(data)
	for m.bytes > 32<<20 || m.lru.Len() > 256 {
		m.bytes -= len(m.lru.Remove(m.lru.Back()).(preview).data)
	}
	return data, nil
}

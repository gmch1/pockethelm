package host

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"golang.org/x/image/webp"
)

type mediaFake struct {
	*fake
	uploaded chan []byte
}

func (f *mediaFake) Call(ctx context.Context, method string, p Object) (Object, error) {
	if method == "fs/writeFile" {
		data, err := base64.StdEncoding.DecodeString(str(p["dataBase64"]))
		f.uploaded <- data
		return Object{}, err
	}
	return f.fake.Call(ctx, method, p)
}

func TestMediaWire(t *testing.T) {
	s, f := prepare(t)
	engine := &mediaFake{f, make(chan []byte, 1)}
	s.engine = engine
	left, right := net.Pipe()
	defer left.Close()
	left.SetDeadline(time.Now().Add(8 * time.Second))
	go s.Serve(t.Context(), right)
	fmt.Fprintln(left, `{"method":"media.open"}`)
	hello := make([]byte, 5)
	if _, err := io.ReadFull(left, hello); err != nil || string(hello) != "PHM1\n" {
		t.Fatal(err)
	}
	s.Notify(Object{"method": "host/changed"})
	send := func(req mediaRequest, body []byte) []byte {
		t.Helper()
		if err := json.NewEncoder(left).Encode(req); err != nil {
			t.Fatal(err)
		}
		if len(body) > 0 {
			if _, err := left.Write(body); err != nil {
				t.Fatal(err)
			}
		}
		var n int32
		if err := binary.Read(left, binary.BigEndian, &n); err != nil || n < 0 || n > mediaChunk {
			t.Fatal(err, n)
		}
		data := make([]byte, n)
		if _, err := io.ReadFull(left, data); err != nil {
			t.Fatal(err)
		}
		return data
	}
	raw := bytes.Repeat([]byte{0, 255, '\n', 125, 1}, 20001)
	t.Setenv("XDG_CACHE_HOME", t.TempDir())
	target := send(mediaRequest{Op: "document", Path: "sample.bin", Size: int64(len(raw))}, raw)
	if data, e := os.ReadFile(string(target)); e != nil || !bytes.Equal(data, raw) {
		t.Fatal("document upload", e)
	}
	dir := t.TempDir()
	path := filepath.Join(dir, "original")
	if err := os.WriteFile(path, raw, 0600); err != nil {
		t.Fatal(err)
	}
	info, _ := os.Stat(path)
	req := mediaRequest{Op: "read", Root: dir, Path: path, Size: info.Size(), Modified: info.ModTime().UnixMilli()}
	var got []byte
	for len(got) < len(raw) {
		req.Offset = int64(len(got))
		got = append(got, send(req, nil)...)
	}
	if !bytes.Equal(got, raw) {
		t.Fatal("original changed")
	}
	send(mediaRequest{Op: "upload", Path: "/tmp/pockethelm-img-test.jpg", Size: int64(len(raw))}, raw)
	if !bytes.Equal(<-engine.uploaded, raw) {
		t.Fatal("binary upload changed")
	}
}

func TestMediaVersionAndPreview(t *testing.T) {
	var store mediaStore
	dir := t.TempDir()
	path := filepath.Join(dir, "image.png")
	var src bytes.Buffer
	if err := png.Encode(&src, image.NewNRGBA(image.Rect(0, 0, 800, 400))); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, src.Bytes(), 0600); err != nil {
		t.Fatal(err)
	}
	st, _ := os.Stat(path)
	req := mediaRequest{Root: dir, Path: path, Size: st.Size(), Modified: st.ModTime().UnixMilli(), Digest: fmt.Sprintf("%x", sha256.Sum256(src.Bytes()))}
	for _, side := range []int{384, 768, 1600, 384} {
		req.Side = side
		b, err := store.read(req)
		if err != nil {
			t.Fatal(err)
		}
		config, err := webp.DecodeConfig(bytes.NewReader(b))
		if err != nil || config.Width != min(800, side) || config.Height != config.Width/2 {
			t.Fatalf("%v %v", err, config)
		}
	}
	if store.lru.Len() != 3 {
		t.Fatal("duplicate cache entry")
	}
	for _, change := range []func(*mediaRequest){
		func(q *mediaRequest) { q.Modified++ }, func(q *mediaRequest) { q.Size++ },
		func(q *mediaRequest) { q.Root = "/" }, func(q *mediaRequest) { q.Digest = "bad" },
		func(q *mediaRequest) { q.Side = 77 }, func(q *mediaRequest) { q.Offset = -1 },
	} {
		bad := req
		change(&bad)
		if _, err := store.read(bad); err == nil {
			t.Fatal("invalid preview accepted")
		}
	}
}

func TestMediaReplacementWithPreservedTime(t *testing.T) {
	var store mediaStore
	dir := t.TempDir()
	path := filepath.Join(dir, "data")
	if err := os.WriteFile(path, []byte("old"), 0600); err != nil {
		t.Fatal(err)
	}
	old, _ := os.Stat(path)
	req := mediaRequest{Root: dir, Path: path, Size: 3, Modified: old.ModTime().UnixMilli(), Stamp: mediaStamp(old)}
	tmp := filepath.Join(dir, "new")
	if err := os.WriteFile(tmp, []byte("new"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(tmp, old.ModTime(), old.ModTime()); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(tmp, path); err != nil {
		t.Fatal(err)
	}
	if _, err := store.read(req); err == nil {
		t.Fatal("read continued on a replaced file")
	}
}

func TestDocumentIsolation(t *testing.T) {
	t.Setenv("XDG_CACHE_HOME", t.TempDir())
	for _, name := range []string{"../x", "/etc/file", ".env", "bad\nx", "a/b"} {
		if _, e := receiveDocument(bytes.NewBufferString("abc"), mediaRequest{Path: name, Size: 3}); e == nil {
			t.Fatal(name)
		}
	}
	req := mediaRequest{Path: "测试.txt", Size: 3}
	if _, e := receiveDocument(bytes.NewBufferString("ab"), req); e == nil {
		t.Fatal("short upload")
	}
	path, e := receiveDocument(bytes.NewBufferString("abc"), req)
	if e != nil {
		t.Fatal(e)
	}
	info, e := os.Stat(string(path))
	if e != nil || info.Mode().Perm() != 0600 {
		t.Fatal(info, e)
	}
	dir, _ := documentDir()
	files, _ := os.ReadDir(dir)
	if len(files) != 1 {
		t.Fatal(files)
	}
	old := time.Now().Add(-25 * time.Hour)
	os.Chtimes(string(path), old, old)
	s, _ := prepare(t)
	s.db.pruneDocuments()
	if _, e = os.Stat(string(path)); !os.IsNotExist(e) {
		t.Fatal("expired file retained")
	}
}

func TestLongDocumentName(t *testing.T) {
	t.Setenv("XDG_CACHE_HOME", t.TempDir())
	for _, n := range []int{71, 72, 92} {
		name := strings.Repeat("文", n) + ".txt"
		path, e := receiveDocument(strings.NewReader("a"), mediaRequest{Path: name, Size: 1})
		base := filepath.Base(string(path))
		if e != nil || len(base) > 255 || !utf8.ValidString(base) || !strings.HasSuffix(base, "文.txt") || !storedDocument.MatchString(base) {
			t.Fatal(n, base, e)
		}
	}
}

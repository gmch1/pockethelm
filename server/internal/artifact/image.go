// Package artifact publishes validated image bytes independently of an engine's
// temporary files. A Store belongs to one host-selected session directory.
package artifact

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"fmt"
	"image"
	_ "image/gif"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"os"
	"regexp"
	"sort"
	"strings"
	"syscall"
	"time"

	_ "golang.org/x/image/webp"
)

const maxBytes = 8 << 20

// Bound the full validation decode. Larger sources require a separate preview.
const maxPixels = 16_000_000

const (
	maxRetainedFiles = 200
	maxRetainedBytes = 200 << 20
)

type Image struct {
	ID     string `json:"id"`
	MIME   string `json:"mime"`
	Size   int    `json:"size"`
	Width  int    `json:"width"`
	Height int    `json:"height"`
}

type Store struct{ root *os.Root }

// Open is for trusted local configuration only. The client never picks the directory.
func Open(dir string) (*Store, error) {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	info, err := os.Lstat(dir)
	if err != nil {
		return nil, err
	}
	if !info.IsDir() || info.Mode().Perm()&0022 != 0 {
		return nil, errors.New("invalid image directory")
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return nil, err
	}
	return &Store{root: root}, nil
}

func (s *Store) Close() error { return s.root.Close() }

func digest(data []byte) string { return fmt.Sprintf("%x", sha256.Sum256(data)) }

var imageName = regexp.MustCompile(`^([a-f0-9]{64})\.(png|jpeg|gif|webp)$`)

// Read accepts a stored ID, never the path supplied by an engine or a phone.
func (s *Store) Read(id string) ([]byte, error) {
	match := imageName.FindStringSubmatch(id)
	if match == nil {
		return nil, errors.New("invalid image ID")
	}
	info, err := s.root.Lstat(id)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Size() <= 0 || info.Size() > maxBytes {
		return nil, errors.New("image unavailable")
	}
	f, err := s.root.Open(id)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, maxBytes+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) != info.Size() || digest(data) != match[1] {
		return nil, errors.New("image content changed")
	}
	return data, nil
}

// Publish takes an explicit stream from the producer. Do not pass arbitrary
// assistant-supplied paths to this boundary. Publish the ready event only on success.
func (s *Store) Publish(r io.Reader) (Image, error) {
	data, err := io.ReadAll(io.LimitReader(r, maxBytes+1))
	if err != nil {
		return Image{}, err
	}
	if len(data) > maxBytes {
		return Image{}, errors.New("image exceeds 8 MiB")
	}
	cfg, format, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil {
		return Image{}, err
	}
	if cfg.Width <= 0 || cfg.Height <= 0 || cfg.Width > 32768 || cfg.Height > 32768 || cfg.Width > maxPixels/cfg.Height {
		return Image{}, errors.New("preview dimensions out of range")
	}
	id := digest(data) + "." + format
	if !imageName.MatchString(id) {
		return Image{}, errors.New("unsupported image type")
	}
	if _, _, err = image.Decode(bytes.NewReader(data)); err != nil {
		return Image{}, err
	}
	lockFile, err := s.root.OpenFile(".publish.lock", os.O_CREATE|os.O_RDWR, 0600)
	if err == nil {
		_ = syscall.Flock(int(lockFile.Fd()), syscall.LOCK_EX)
		defer func() {
			_ = syscall.Flock(int(lockFile.Fd()), syscall.LOCK_UN)
			_ = lockFile.Close()
		}()
	}
	// A private staging file and create-only link avoid partial reads and overwrites.
	tmp := ".staging-" + rand.Text()
	f, err := s.root.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return Image{}, err
	}
	defer s.root.Remove(tmp)
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return Image{}, err
	}
	if closeErr != nil {
		return Image{}, closeErr
	}
	if err = s.root.Link(tmp, id); err != nil {
		if !errors.Is(err, os.ErrExist) {
			return Image{}, err
		}
		now := time.Now()
		_ = s.root.Chtimes(id, now, now)
	}
	dir, err := s.root.Open(".")
	if err != nil {
		return Image{}, err
	}
	defer dir.Close()
	if err = dir.Sync(); err != nil {
		return Image{}, err
	}
	if _, err = s.Read(id); err != nil {
		return Image{}, err
	}
	s.prune(id)
	return Image{ID: id, MIME: "image/" + format, Size: len(data), Width: cfg.Width, Height: cfg.Height}, nil
}

func (s *Store) prune(keep string) {
	dir, err := s.root.Open(".")
	if err != nil {
		return
	}
	entries, err := dir.ReadDir(-1)
	_ = dir.Close()
	if err != nil {
		return
	}
	type item struct {
		name string
		size int64
		mod  time.Time
	}
	var files []item
	var total int64
	staleCutoff := time.Now().Add(-1 * time.Hour)
	for _, entry := range entries {
		name := entry.Name()
		if strings.HasPrefix(name, ".staging-") {
			if info, e := s.root.Lstat(name); e == nil && info.Mode().IsRegular() && info.ModTime().Before(staleCutoff) {
				_ = s.root.Remove(name)
			}
			continue
		}
		if !imageName.MatchString(name) {
			continue
		}
		info, e := s.root.Lstat(name)
		if e != nil || !info.Mode().IsRegular() {
			continue
		}
		total += info.Size()
		files = append(files, item{name: name, size: info.Size(), mod: info.ModTime()})
	}
	if len(files) <= maxRetainedFiles && total <= maxRetainedBytes {
		return
	}
	sort.Slice(files, func(i, j int) bool { return files[i].mod.Before(files[j].mod) })
	count := len(files)
	for _, f := range files {
		if count <= maxRetainedFiles && total <= maxRetainedBytes {
			break
		}
		if f.name == keep {
			continue
		}
		if err := s.root.Remove(f.name); err == nil || errors.Is(err, os.ErrNotExist) {
			count--
			total -= f.size
		}
	}
}

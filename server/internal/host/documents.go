package host

import (
	"io"
	"os"
	"path/filepath"
	"regexp"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
)

// A phone supplies a display name only. Never accept an upload destination.
var documentName = regexp.MustCompile(`^[\p{L}\p{N}_-][\p{L}\p{N}._-]{0,95}$`)
var storedDocument = regexp.MustCompile(`^[a-f0-9-]{36}_[\p{L}\p{N}_.-]+$`)

func documentDir() (string, error) {
	home, e := os.UserCacheDir()
	if e != nil {
		return "", e
	}
	return filepath.Join(home, "pockethelm", "incoming"), nil
}

func receiveDocument(in io.Reader, req mediaRequest) ([]byte, error) {
	dir, e := documentDir()
	if e != nil || !documentName.MatchString(req.Path) || req.Size <= 0 || req.Size > maxUpload {
		return nil, errMedia
	}
	if e = os.MkdirAll(dir, 0700); e != nil {
		return nil, e
	}
	info, e := os.Lstat(dir)
	if e != nil || !info.IsDir() || info.Mode().Perm()&0077 != 0 {
		return nil, errMedia
	}
	prefix := uuid.NewString() + "_"
	name := req.Path
	if len(prefix)+len(name) > 255 {
		// Keep the suffix, including the extension, without splitting a rune.
		name = name[len(name)-(255-len(prefix)):]
		for !utf8.RuneStart(name[0]) {
			name = name[1:]
		}
	}
	path := filepath.Join(dir, prefix+name)
	f, e := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if e != nil {
		return nil, e
	}
	_, e = io.CopyN(f, in, req.Size)
	closeErr := f.Close()
	if e != nil || closeErr != nil {
		os.Remove(path)
		return nil, errMedia
	}
	return []byte(path), nil
}

func pruneDocuments() {
	dir, e := documentDir()
	if e != nil {
		return
	}
	info, e := os.Lstat(dir)
	if e != nil || !info.IsDir() {
		return
	}
	entries, _ := os.ReadDir(dir)
	for _, file := range entries {
		if !storedDocument.MatchString(file.Name()) {
			continue
		}
		if info, e := file.Info(); e == nil && info.Mode().IsRegular() && time.Since(info.ModTime()) > 24*time.Hour {
			os.Remove(filepath.Join(dir, file.Name()))
		}
	}
}

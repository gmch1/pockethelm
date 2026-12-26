package host

import (
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
)

// A phone supplies a display name only. Never accept an upload destination.
var documentName = regexp.MustCompile(`^[\p{L}\p{N}_-][\p{L}\p{N}._-]{0,95}$`)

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

// The mobile composer embeds @<absolute managed path> in text. Keep the
// existing wire format and derive references from durable rows, including old ones.
var managedName = regexp.MustCompile(`^[a-f0-9-]{36}_[\p{L}\p{N}_.-]+`)
var storedDocument = regexp.MustCompile(managedName.String() + "$")

func documentRefs(dir string, msg Object) map[string]bool {
	refs := map[string]bool{}
	for _, v := range array(msg["input"]) {
		parts := strings.Split(str(object(v)["text"]), "@"+dir+"/")
		for _, part := range parts[1:] {
			if name := managedName.FindString(part); name != "" {
				refs[name] = true
			}
		}
	}
	return refs
}

// Give the native queue a full retention interval after handoff.
func (s *Store) renewDocuments(msg Object) bool {
	s.documents.Lock()
	defer s.documents.Unlock()
	return checkDocuments(msg, true)
}

// The caller holds the document lock until the database commit or handoff check.
func checkDocuments(msg Object, renew bool) bool {
	dir, err := documentDir()
	if err != nil {
		for _, v := range array(msg["input"]) {
			if strings.Contains(str(object(v)["text"]), "/pockethelm/incoming/") {
				return false
			}
		}
		return true
	}
	refs := documentRefs(dir, msg)
	if len(refs) == 0 {
		return true
	}
	if info, e := os.Lstat(dir); e != nil || !info.IsDir() {
		return false
	}
	now := time.Now()
	for name := range refs {
		path := filepath.Join(dir, name)
		if info, e := os.Lstat(path); e != nil || !info.Mode().IsRegular() {
			return false
		}
		if renew && os.Chtimes(path, now, now) != nil {
			return false
		}
	}
	return true
}

func (s *Store) pruneDocuments() {
	s.documents.Lock()
	defer s.documents.Unlock()
	dir, e := documentDir()
	if e != nil {
		return
	}
	info, e := os.Lstat(dir)
	if e != nil || !info.IsDir() {
		return
	}
	entries, err := os.ReadDir(dir)
	if err != nil || len(entries) == 0 {
		return
	}
	rows, err := s.db.Query("SELECT payload FROM inbox WHERE state!='done'")
	if err != nil {
		return
	}
	defer rows.Close()
	keep := map[string]bool{}
	for rows.Next() {
		var raw []byte
		if rows.Scan(&raw) != nil {
			return
		}
		msg, e := decode(raw)
		if e != nil {
			return
		}
		for name := range documentRefs(dir, msg) {
			keep[name] = true
		}
	}
	if rows.Err() != nil {
		return
	}
	for _, file := range entries {
		if keep[file.Name()] || !storedDocument.MatchString(file.Name()) {
			continue
		}
		if info, e := file.Info(); e == nil && info.Mode().IsRegular() && time.Since(info.ModTime()) > 24*time.Hour {
			os.Remove(filepath.Join(dir, file.Name()))
		}
	}
}

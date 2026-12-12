package artifact

import (
	"bytes"
	"image"
	"image/color"
	"image/png"
	"os"
	"path/filepath"
	"testing"
)

func snapshot(t *testing.T, red uint8) []byte {
	t.Helper()
	m := image.NewRGBA(image.Rect(0, 0, 8, 7))
	m.Set(0, 0, color.RGBA{R: red, A: 255})
	var buf bytes.Buffer
	if err := png.Encode(&buf, m); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func openStore(t *testing.T, folder string) *Store {
	t.Helper()
	s, err := Open(folder)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s
}

func TestDeliveryOutlivesSourceAndRestart(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "临时 #1.png")
	root := filepath.Join(dir, "session")
	s := openStore(t, root)
	original := snapshot(t, 10)
	publish := func(data []byte) Image {
		if err := os.WriteFile(path, data, 0600); err != nil {
			t.Fatal(err)
		}
		f, err := os.Open(path)
		if err != nil {
			t.Fatal(err)
		}
		defer f.Close()
		ref, err := s.Publish(f)
		if err != nil {
			t.Fatal(err)
		}
		return ref
	}
	a, b := publish(original), publish(snapshot(t, 20))
	if a.ID == b.ID || a.Width != 8 || a.Height != 7 || a.MIME != "image/png" || a.Size != len(original) {
		t.Fatal(a, b)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	restored := openStore(t, root)
	got, err := restored.Read(a.ID)
	if err != nil || !bytes.Equal(got, original) {
		t.Fatal("lost original", err)
	}
	if _, err := openStore(t, filepath.Join(dir, "other")).Read(a.ID); err == nil {
		t.Fatal("crossed stores")
	}
}

func TestBadInputDoesNotPublish(t *testing.T) {
	dir := t.TempDir()
	s := openStore(t, dir)
	content := snapshot(t, 30)
	for _, data := range [][]byte{nil, []byte("not an image"), content[:len(content)-12], make([]byte, maxBytes+1)} {
		if _, err := s.Publish(bytes.NewReader(data)); err == nil {
			t.Fatal("accepted invalid bytes")
		}
	}
	entries, err := os.ReadDir(dir)
	if err != nil || len(entries) != 0 {
		t.Fatal(entries, err)
	}
}

func TestImmutableAndChecked(t *testing.T) {
	dir := t.TempDir()
	s := openStore(t, dir)
	data := snapshot(t, 40)
	ref, err := s.Publish(bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	again, err := s.Publish(bytes.NewReader(data))
	if err != nil || again != ref {
		t.Fatal("duplicate", err)
	}
	if err := os.WriteFile(filepath.Join(dir, ref.ID), snapshot(t, 41), 0600); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{ref.ID, "../" + ref.ID, filepath.Join(dir, ref.ID)} {
		if _, err := s.Read(id); err == nil {
			t.Fatal(id)
		}
	}
	if _, err := s.Publish(bytes.NewReader(data)); err == nil {
		t.Fatal("overwrote conflicting file")
	}
}

func TestConcurrentPublish(t *testing.T) {
	dir := t.TempDir()
	s := openStore(t, dir)
	data := snapshot(t, 1)
	for i := 0; i < 6; i++ {
		t.Run("publish", func(t *testing.T) {
			t.Parallel()
			img, err := s.Publish(bytes.NewReader(data))
			if err != nil || img.ID != digest(data)+".png" {
				t.Fatal(img, err)
			}
		})
	}
}

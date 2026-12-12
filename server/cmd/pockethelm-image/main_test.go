package main

import (
	"bytes"
	"crypto/sha256"
	"fmt"
	"image"
	"image/png"
	"os"
	"path/filepath"
	"testing"
)

func TestExportForPhone(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	var data, link bytes.Buffer
	if err := png.Encode(&data, image.NewGray(image.Rect(0, 0, 9, 7))); err != nil {
		t.Fatal(err)
	}
	if err := export(bytes.NewReader(data.Bytes()), &link); err != nil {
		t.Fatal(err)
	}
	name := fmt.Sprintf("%x.png", sha256.Sum256(data.Bytes()))
	if link.String() != "![图片](~/.local/state/pockethelm/screenshots/"+name+")\n" {
		t.Fatal(link.String())
	}
	out, err := os.ReadFile(filepath.Join(home, ".local/state/pockethelm/screenshots", name))
	if err != nil || !bytes.Equal(out, data.Bytes()) {
		t.Fatal("export did not match", err)
	}
	link.Reset()
	if err := export(bytes.NewReader([]byte("invalid")), &link); err == nil || link.Len() != 0 {
		t.Fatal("published unavailable image")
	}
}

// Trusted, local export for direct-connect clients. Never register this as an SSH route.
package main

import (
	"fmt"
	"io"
	"os"
	"path/filepath"

	"github.com/gmch1/pockethelm/server/internal/artifact"
)

func main() {
	if err := export(os.Stdin, os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func export(input io.Reader, output io.Writer) error {
	home, err := os.UserHomeDir()
	if err != nil {
		return err
	}
	s, err := artifact.Open(filepath.Join(home, ".local/state/pockethelm/screenshots"))
	if err != nil {
		return err
	}
	defer s.Close()
	img, err := s.Publish(input)
	if err != nil {
		return err
	}
	_, err = fmt.Fprintf(output, "![图片](~/.local/state/pockethelm/screenshots/%s)\n", img.ID)
	return err
}

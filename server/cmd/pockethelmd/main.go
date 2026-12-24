// Linux user service. SSH runs only the "connect" subcommand.
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"github.com/gmch1/pockethelm/server/internal/host"
)

func main() {
	syscall.Umask(0077)
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func run() error {
	if len(os.Args) != 2 {
		return errors.New("用法：pockethelmd serve | connect | status")
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return err
	}
	dir := os.Getenv("POCKETHELM_STATE")
	if dir == "" {
		dir = filepath.Join(home, ".local/state/pockethelm/host")
	}
	sock := filepath.Join(dir, "host.sock")
	switch os.Args[1] {
	case "serve":
		ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
		defer cancel()
		return serve(ctx, dir, sock)
	case "connect", "status":
		c, err := net.DialTimeout("unix", sock, 3*time.Second)
		if err != nil {
			return errors.New("开发机上的 PocketHelm 服务没有运行")
		}
		defer c.Close()
		if os.Args[1] == "status" {
			c.SetDeadline(time.Now().Add(4 * time.Second))
			if _, err = fmt.Fprintln(c, `{"id":1,"method":"initialize","params":{}}`); err != nil {
				return err
			}
			var ack struct {
				Result struct {
					Version int `json:"pockethelm"`
				} `json:"result"`
			}
			if json.NewDecoder(bufio.NewReader(c)).Decode(&ack) != nil || ack.Result.Version != host.Version {
				return errors.New("无法确认服务版本")
			}
			fmt.Println("PocketHelm 服务已连接 Codex")
			return nil
		}
		go func() { _, _ = io.Copy(c, os.Stdin); _ = c.Close() }()
		_, _ = io.Copy(os.Stdout, c)
		return nil
	default:
		return errors.New("不支持此操作")
	}
}

func serve(ctx context.Context, dir, sock string) error {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	info, err := os.Lstat(dir)
	if err != nil {
		return err
	}
	if !info.IsDir() || info.Mode().Perm()&0077 != 0 {
		return errors.New("服务目录需要仅当前用户可读写")
	}
	lock, err := os.OpenFile(filepath.Join(dir, "lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return err
	}
	defer lock.Close()
	if syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errors.New("已有服务在运行")
	}
	db, err := host.OpenStore(filepath.Join(dir, "host.sqlite"))
	if err != nil {
		return err
	}
	defer db.Close()
	bin := os.Getenv("POCKETHELM_CODEX")
	if bin == "" {
		bin = "codex"
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	engine, err := host.OpenCodex(ctx, bin)
	if err != nil {
		return err
	}
	s := host.New(db, engine)
	go func() { engine.Run(s.Notify); cancel() }()
	start, stop := context.WithTimeout(ctx, 15*time.Second)
	defer stop()
	if _, err = engine.Initialize(start); err != nil {
		return err
	}
	if fi, err := os.Lstat(sock); err == nil {
		if fi.Mode()&os.ModeSocket == 0 {
			return errors.New("服务地址被其他文件占用")
		}
		if err = os.Remove(sock); err != nil {
			return err
		}
	}
	l, err := net.Listen("unix", sock)
	if err != nil {
		return err
	}
	defer l.Close()
	go func() { <-ctx.Done(); l.Close() }()
	go s.Work(ctx)
	for {
		c, err := l.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		go s.Serve(ctx, c)
	}
}

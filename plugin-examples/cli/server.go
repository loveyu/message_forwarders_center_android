package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"runtime/debug"
	"sync"
	"syscall"
)

const (
	cliDefaultGoGCPercent     = 50
	cliDefaultGoMemLimitBytes = int64(48 * 1024 * 1024)
)

type cliWireRequest struct {
	Cmd  string   `json:"cmd"`
	Cwd  string   `json:"cwd"`
	Args []string `json:"args"`
	Env  []string `json:"env"`
}

var (
	serverMu       sync.Mutex
	serverListener *net.UnixListener
	serverSockPath string
	serverRunning  bool
)

func startCliServer(sockPath string) error {
	serverMu.Lock()
	defer serverMu.Unlock()

	if serverRunning && serverListener != nil && serverSockPath == sockPath {
		return nil
	}
	if serverListener != nil {
		_ = serverListener.Close()
		serverListener = nil
		serverRunning = false
	}

	// GOOS=android c-shared 启动入口固定传空 envv，在此显式初始化 GC 内存上限、时区与可写临时目录，
	// 确保 CGO 版 sqlite3（SQLITE_TMPDIR）与 Go os.TempDir()（TMPDIR）在 Android 沙箱下均可写。
	refreshAndroidTimezone()
	debug.SetGCPercent(cliDefaultGoGCPercent)
	debug.SetMemoryLimit(cliDefaultGoMemLimitBytes)
	tmpDir := filepath.Join(filepath.Dir(sockPath), "tmp")
	if err := os.MkdirAll(tmpDir, 0o700); err == nil {
		_ = os.Setenv("TMPDIR", tmpDir)
		_ = os.Setenv("SQLITE_TMPDIR", tmpDir)
	}

	_ = os.Remove(sockPath)

	addr, err := net.ResolveUnixAddr("unix", sockPath)
	if err != nil {
		return err
	}
	ln, err := net.ListenUnix("unix", addr)
	if err != nil {
		return err
	}
	_ = os.Chmod(sockPath, 0o600)
	ln.SetUnlinkOnClose(true)

	serverListener = ln
	serverSockPath = sockPath
	serverRunning = true

	go acceptLoop(ln)
	return nil
}

func stopCliServer() {
	serverMu.Lock()
	ln := serverListener
	serverListener = nil
	serverRunning = false
	serverMu.Unlock()
	if ln != nil {
		_ = ln.Close()
	}
}

func isCliServerRunning() bool {
	serverMu.Lock()
	defer serverMu.Unlock()
	return serverRunning
}

func acceptLoop(ln *net.UnixListener) {
	for {
		conn, err := ln.AcceptUnix()
		if err != nil {
			serverMu.Lock()
			if serverListener == ln {
				serverRunning = false
				serverListener = nil
			}
			serverMu.Unlock()
			return
		}
		go handleClientConn(conn)
	}
}

func handleClientConn(conn *net.UnixConn) {
	defer conn.Close()

	// 读取 4 字节大端 JSON 长度 + SCM_RIGHTS 透传的 [stdin, stdout, stderr] 三个 fd
	lenBuf := make([]byte, 4)
	oob := make([]byte, syscall.CmsgSpace(3*4))
	n, oobn, _, _, err := conn.ReadMsgUnix(lenBuf, oob)
	if err != nil || n != 4 {
		return
	}
	msgs, err := syscall.ParseSocketControlMessage(oob[:oobn])
	if err != nil {
		return
	}
	var fds []int
	for _, m := range msgs {
		parsed, pErr := syscall.ParseUnixRights(&m)
		if pErr == nil {
			fds = append(fds, parsed...)
		}
	}
	if len(fds) < 3 {
		for _, fd := range fds {
			_ = syscall.Close(fd)
		}
		return
	}

	stdinFile := os.NewFile(uintptr(fds[0]), "stdin")
	stdoutFile := os.NewFile(uintptr(fds[1]), "stdout")
	stderrFile := os.NewFile(uintptr(fds[2]), "stderr")
	defer stdinFile.Close()
	defer stdoutFile.Close()
	defer stderrFile.Close()
	for _, extraFd := range fds[3:] {
		_ = syscall.Close(extraFd)
	}

	jsonLen := binary.BigEndian.Uint32(lenBuf)
	if jsonLen == 0 || jsonLen > 4*1024*1024 {
		writeExitCode(conn, 126)
		return
	}
	payload := make([]byte, jsonLen)
	if _, err := io.ReadFull(conn, payload); err != nil {
		writeExitCode(conn, 126)
		return
	}

	var req cliWireRequest
	if err := json.Unmarshal(payload, &req); err != nil {
		_, _ = fmt.Fprintf(stderrFile, "fgcmd: 请求解析失败: %v\n", err)
		writeExitCode(conn, 126)
		return
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	winchCh := make(chan struct{}, 4)

	// 异步读取 fgcmd 转发的控制信号字节（SIGINT=2, SIGTERM=15, SIGHUP=1, SIGWINCH=28）
	go func() {
		buf := make([]byte, 16)
		for {
			rn, rErr := conn.Read(buf)
			if rErr != nil {
				cancel()
				return
			}
			for i := 0; i < rn; i++ {
				switch buf[i] {
				case byte(syscall.SIGINT), byte(syscall.SIGTERM), byte(syscall.SIGHUP):
					cancel()
				case byte(syscall.SIGWINCH):
					select {
					case winchCh <- struct{}{}:
					default:
					}
				}
			}
		}
	}()

	inv := &Invocation{
		Ctx:     ctx,
		WinchCh: winchCh,
		Cmd:     req.Cmd,
		Cwd:     req.Cwd,
		Args:    req.Args,
		Env:     req.Env,
		Stdin:   stdinFile,
		Stdout:  stdoutFile,
		Stderr:  stderrFile,
	}

	exitCode := dispatchCommand(inv)
	writeExitCode(conn, exitCode)
}

func writeExitCode(conn *net.UnixConn, code int) {
	var buf [4]byte
	binary.BigEndian.PutUint32(buf[:], uint32(int32(code)))
	_, _ = conn.Write(buf[:])
}

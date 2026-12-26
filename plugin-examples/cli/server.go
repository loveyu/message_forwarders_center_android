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

	"golang.org/x/sys/unix"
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
	n, oobn, flags, _, err := conn.ReadMsgUnix(lenBuf, oob)
	var fds []int
	if oobn > 0 {
		if msgs, parseErr := syscall.ParseSocketControlMessage(oob[:oobn]); parseErr == nil {
			for _, m := range msgs {
				if parsed, pErr := syscall.ParseUnixRights(&m); pErr == nil {
					fds = append(fds, parsed...)
				}
			}
		}
	}
	if err != nil || n != 4 || flags&syscall.MSG_CTRUNC != 0 || len(fds) < 3 {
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
	stdinReader, err := newCtxFdReader(ctx, fds[0])
	if err != nil {
		_, _ = fmt.Fprintf(stderrFile, "fgcmd: 初始化 stdin 唤醒通道失败: %v\n", err)
		writeExitCode(conn, 126)
		return
	}
	defer stdinReader.Close()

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
		Stdin:   stdinReader,
		Stdout:  stdoutFile,
		Stderr:  stderrFile,
	}

	exitCode := dispatchCommand(inv)
	// 先取消上下文并等待所有在途 stdin poll/read 退出，避免命令结束后残留协程抢占 zsh PTY 输入
	cancel()
	stdinReader.Close()
	writeExitCode(conn, exitCode)
}

// ctxFdReader 基于 poll({fd, cancelPipe}) 实现可取消的阻塞 fd 读取，不修改共享 PTY 的 O_NONBLOCK 标志。
type ctxFdReader struct {
	ctx       context.Context
	fd        int
	cancelR   int
	cancelW   int
	doneCh    chan struct{}
	wakeOnce  sync.Once
	closeOnce sync.Once
	mu        sync.RWMutex
	closed    bool
}

func newCtxFdReader(ctx context.Context, fd int) (*ctxFdReader, error) {
	var p [2]int
	if err := unix.Pipe2(p[:], unix.O_NONBLOCK|unix.O_CLOEXEC); err != nil {
		return nil, err
	}
	r := &ctxFdReader{
		ctx:     ctx,
		fd:      fd,
		cancelR: p[0],
		cancelW: p[1],
		doneCh:  make(chan struct{}),
	}
	go func() {
		select {
		case <-ctx.Done():
			r.wake()
		case <-r.doneCh:
		}
	}()
	return r, nil
}

func (r *ctxFdReader) Fd() uintptr {
	return uintptr(r.fd)
}

func (r *ctxFdReader) wake() {
	r.wakeOnce.Do(func() {
		var b [1]byte
		b[0] = 1
		for {
			_, err := unix.Write(r.cancelW, b[:])
			if err == unix.EINTR {
				continue
			}
			break
		}
	})
}

func (r *ctxFdReader) Read(p []byte) (int, error) {
	r.mu.RLock()
	defer r.mu.RUnlock()

	if r.closed {
		return 0, context.Canceled
	}
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}

	pfds := []unix.PollFd{
		{Fd: int32(r.fd), Events: unix.POLLIN},
		{Fd: int32(r.cancelR), Events: unix.POLLIN},
	}
	for {
		if err := r.ctx.Err(); err != nil {
			return 0, err
		}
		pfds[0].Revents = 0
		pfds[1].Revents = 0
		n, err := unix.Poll(pfds, -1)
		if err != nil {
			if err == unix.EINTR {
				continue
			}
			return 0, err
		}
		if n == 0 {
			continue
		}
		if pfds[1].Revents != 0 {
			if err := r.ctx.Err(); err != nil {
				return 0, err
			}
			return 0, context.Canceled
		}
		if pfds[0].Revents&unix.POLLNVAL != 0 {
			return 0, syscall.EBADF
		}
		if pfds[0].Revents&(unix.POLLIN|unix.POLLHUP|unix.POLLERR) != 0 {
			for {
				nr, rErr := unix.Read(r.fd, p)
				if rErr == unix.EINTR {
					if err := r.ctx.Err(); err != nil {
						return 0, err
					}
					continue
				}
				if rErr != nil {
					return 0, rErr
				}
				if nr == 0 {
					return 0, io.EOF
				}
				return nr, nil
			}
		}
	}
}

func (r *ctxFdReader) Close() {
	r.closeOnce.Do(func() {
		r.wake()
		close(r.doneCh)
		r.mu.Lock()
		r.closed = true
		_ = unix.Close(r.cancelR)
		_ = unix.Close(r.cancelW)
		r.mu.Unlock()
	})
}

func writeExitCode(conn *net.UnixConn, code int) {
	var buf [4]byte
	binary.BigEndian.PutUint32(buf[:], uint32(int32(code)))
	_, _ = conn.Write(buf[:])
}

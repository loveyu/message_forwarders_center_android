package main

import (
	"bufio"
	"fmt"
	"io"
	"net"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/pkg/sftp"
	"golang.org/x/crypto/ssh"
	"golang.org/x/term"
)

type sshCommonOpts struct {
	port         int
	identityFile string
	user         string
	host         string
}

func dialSSH(inv *Invocation, opts sshCommonOpts) (*ssh.Client, error) {
	user := opts.user
	if user == "" {
		user = inv.Getenv("USER")
		if user == "" {
			user = "root"
		}
	}
	port := opts.port
	if port <= 0 {
		port = 22
	}

	var authMethods []ssh.AuthMethod
	// 1. 尝试指定私钥或默认 ~/.ssh/id_ed25519 / id_rsa
	keyCandidates := []string{}
	if opts.identityFile != "" {
		keyCandidates = append(keyCandidates, inv.ResolvePath(opts.identityFile))
	} else if home := inv.Getenv("HOME"); home != "" {
		keyCandidates = append(
			keyCandidates,
			filepath.Join(home, ".ssh", "id_ed25519"),
			filepath.Join(home, ".ssh", "id_rsa"),
		)
	}
	for _, kp := range keyCandidates {
		data, err := os.ReadFile(kp)
		if err != nil {
			continue
		}
		signer, err := ssh.ParsePrivateKey(data)
		if err != nil {
			if pass := inv.Getenv("SSH_KEY_PASS"); pass != "" {
				signer, err = ssh.ParsePrivateKeyWithPassphrase(data, []byte(pass))
			}
		}
		if err == nil {
			authMethods = append(authMethods, ssh.PublicKeys(signer))
		}
	}

	// 2. 密码认证（优先环境变量 SSH_PASS，交互终端时提示输入）
	if pass := inv.Getenv("SSH_PASS"); pass != "" {
		authMethods = append(authMethods, ssh.Password(pass))
	} else {
		authMethods = append(authMethods, ssh.PasswordCallback(func() (string, error) {
			return readPassword(inv, fmt.Sprintf("%s@%s's password: ", user, opts.host))
		}))
		authMethods = append(authMethods, ssh.KeyboardInteractive(func(_, instruction string, questions []string, echos []bool) ([]string, error) {
			if instruction != "" {
				_, _ = fmt.Fprintln(inv.Stderr, instruction)
			}
			answers := make([]string, len(questions))
			for i, q := range questions {
				if echos[i] {
					_, _ = fmt.Fprint(inv.Stderr, q)
					line, _ := bufio.NewReader(inv.Stdin).ReadString('\n')
					answers[i] = strings.TrimRight(line, "\r\n")
				} else {
					p, err := readPassword(inv, q)
					if err != nil {
						return nil, err
					}
					answers[i] = p
				}
			}
			return answers, nil
		}))
	}

	cfg := &ssh.ClientConfig{
		User:            user,
		Auth:            authMethods,
		HostKeyCallback: ssh.InsecureIgnoreHostKey(),
		Timeout:         15 * time.Second,
	}
	addr := net.JoinHostPort(opts.host, strconv.Itoa(port))
	dialer := &net.Dialer{Timeout: 15 * time.Second}
	rawConn, err := dialer.DialContext(inv.Ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	// 手动 ssh.NewClientConn 不会自动应用 cfg.Timeout，须显式设置握手 deadline 并联动 ctx 取消关闭连接
	_ = rawConn.SetDeadline(time.Now().Add(cfg.Timeout))
	handshakeDone := make(chan struct{})
	go func() {
		select {
		case <-inv.Ctx.Done():
			_ = rawConn.Close()
		case <-handshakeDone:
		}
	}()
	c, chans, reqs, err := ssh.NewClientConn(rawConn, addr, cfg)
	close(handshakeDone)
	if err != nil {
		_ = rawConn.Close()
		return nil, err
	}
	_ = rawConn.SetDeadline(time.Time{})
	return ssh.NewClient(c, chans, reqs), nil
}

func readPassword(inv *Invocation, prompt string) (string, error) {
	_, _ = fmt.Fprint(inv.Stderr, prompt)
	fd := int(inv.Stdin.Fd())
	if term.IsTerminal(fd) {
		b, err := term.ReadPassword(fd)
		_, _ = fmt.Fprintln(inv.Stderr)
		return string(b), err
	}
	line, err := bufio.NewReader(inv.Stdin).ReadString('\n')
	return strings.TrimRight(line, "\r\n"), err
}

func parseUserHost(target string) (user, host string) {
	if idx := strings.LastIndex(target, "@"); idx >= 0 {
		return target[:idx], target[idx+1:]
	}
	return "", target
}

func runSsh(inv *Invocation) int {
	opts := sshCommonOpts{port: 22}
	noCmd := false
	forceTty := false
	disableTty := false
	var localForwards []string
	var positional []string

	args := inv.Args
	for i := 0; i < len(args); i++ {
		a := args[i]
		if len(positional) > 0 {
			positional = append(positional, a)
			continue
		}
		switch a {
		case "-h", "--help":
			_, _ = fmt.Fprintln(inv.Stdout, "用法: ssh [-p port] [-i keyfile] [-L localPort:remoteHost:remotePort] [-N] [-t|-T] [user@]host [command...]")
			return 0
		case "-p":
			if i+1 < len(args) {
				i++
				opts.port, _ = strconv.Atoi(args[i])
			}
		case "-i":
			if i+1 < len(args) {
				i++
				opts.identityFile = args[i]
			}
		case "-l":
			if i+1 < len(args) {
				i++
				opts.user = args[i]
			}
		case "-L":
			if i+1 < len(args) {
				i++
				localForwards = append(localForwards, args[i])
			}
		case "-N":
			noCmd = true
		case "-t":
			forceTty = true
		case "-T":
			disableTty = true
		case "-o":
			// 兼容常见 -o Option=Value 参数（忽略未知项）
			if i+1 < len(args) {
				i++
			}
		default:
			positional = append(positional, a)
		}
	}

	if len(positional) == 0 {
		_, _ = fmt.Fprintln(inv.Stderr, "ssh: 缺少目标主机，示例: ssh root@192.168.1.1")
		return 2
	}
	u, h := parseUserHost(positional[0])
	if u != "" {
		opts.user = u
	}
	opts.host = h
	remoteCmd := strings.Join(positional[1:], " ")

	client, err := dialSSH(inv, opts)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "ssh: 连接失败: %v\n", err)
		return 255
	}
	defer client.Close()

	// 处理 -L 本地端口转发
	for _, spec := range localForwards {
		if err := startLocalForward(inv, client, spec); err != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "ssh: 端口转发 %s 失败: %v\n", spec, err)
			return 255
		}
	}
	if noCmd {
		<-inv.Ctx.Done()
		return 0
	}

	session, err := client.NewSession()
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "ssh: 创建会话失败: %v\n", err)
		return 255
	}
	defer session.Close()

	session.Stdin = inv.Stdin
	session.Stdout = inv.Stdout
	session.Stderr = inv.Stderr

	inFd := int(inv.Stdin.Fd())
	useTty := !disableTty && (forceTty || (remoteCmd == "" && term.IsTerminal(inFd)))
	if useTty {
		termType := inv.Getenv("TERM")
		if termType == "" {
			termType = "xterm-256color"
		}
		cols, rows, sErr := term.GetSize(inFd)
		if sErr != nil || cols <= 0 || rows <= 0 {
			cols, rows = 80, 24
		}
		if term.IsTerminal(inFd) {
			if oldState, rErr := term.MakeRaw(inFd); rErr == nil {
				defer func() { _ = term.Restore(inFd, oldState) }()
			}
		}
		modes := ssh.TerminalModes{
			ssh.ECHO:          1,
			ssh.TTY_OP_ISPEED: 14400,
			ssh.TTY_OP_OSPEED: 14400,
		}
		if err := session.RequestPty(termType, rows, cols, modes); err != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "ssh: 请求 PTY 失败: %v\n", err)
			return 255
		}
		go func() {
			for {
				select {
				case <-inv.Ctx.Done():
					return
				case _, ok := <-inv.WinchCh:
					if !ok {
						return
					}
					if c, r, e := term.GetSize(inFd); e == nil && c > 0 && r > 0 {
						_ = session.WindowChange(r, c)
					}
				}
			}
		}()
	}

	go func() {
		<-inv.Ctx.Done()
		_ = session.Signal(ssh.SIGINT)
		_ = session.Close()
	}()

	var runErr error
	if remoteCmd != "" {
		runErr = session.Run(remoteCmd)
	} else {
		if err := session.Shell(); err != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "ssh: 启动远端 Shell 失败: %v\n", err)
			return 255
		}
		runErr = session.Wait()
	}

	if runErr != nil {
		if exitErr, ok := runErr.(*ssh.ExitError); ok {
			return exitErr.ExitStatus()
		}
		if inv.Ctx.Err() != nil {
			return 130
		}
		_, _ = fmt.Fprintf(inv.Stderr, "ssh: %v\n", runErr)
		return 1
	}
	return 0
}

func startLocalForward(inv *Invocation, client *ssh.Client, spec string) error {
	parts := strings.Split(spec, ":")
	var listenAddr, remoteAddr string
	switch len(parts) {
	case 3:
		listenAddr = "127.0.0.1:" + parts[0]
		remoteAddr = net.JoinHostPort(parts[1], parts[2])
	case 4:
		listenAddr = net.JoinHostPort(parts[0], parts[1])
		remoteAddr = net.JoinHostPort(parts[2], parts[3])
	default:
		return fmt.Errorf("格式应为 [bind:]localPort:remoteHost:remotePort")
	}
	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return err
	}
	go func() {
		<-inv.Ctx.Done()
		_ = ln.Close()
	}()
	go func() {
		for {
			localConn, err := ln.Accept()
			if err != nil {
				return
			}
			go func(lc net.Conn) {
				defer lc.Close()
				rc, err := client.Dial("tcp", remoteAddr)
				if err != nil {
					return
				}
				defer rc.Close()
				done := make(chan struct{}, 2)
				go func() { _, _ = io.Copy(rc, lc); done <- struct{}{} }()
				go func() { _, _ = io.Copy(lc, rc); done <- struct{}{} }()
				<-done
			}(localConn)
		}
	}()
	return nil
}

func runScp(inv *Invocation) int {
	opts := sshCommonOpts{port: 22}
	var positional []string
	for i := 0; i < len(inv.Args); i++ {
		a := inv.Args[i]
		switch a {
		case "-h", "--help":
			_, _ = fmt.Fprintln(inv.Stdout, "用法: scp [-P port] [-i keyfile] <src> <dst>（支持 user@host:path 双向传输）")
			return 0
		case "-P", "-p":
			if i+1 < len(inv.Args) {
				i++
				opts.port, _ = strconv.Atoi(inv.Args[i])
			}
		case "-i":
			if i+1 < len(inv.Args) {
				i++
				opts.identityFile = inv.Args[i]
			}
		default:
			positional = append(positional, a)
		}
	}
	if len(positional) != 2 {
		_, _ = fmt.Fprintln(inv.Stderr, "scp: 需要源路径和目标路径，例如 scp local.txt user@host:/tmp/")
		return 2
	}
	src, dst := positional[0], positional[1]
	srcRemote := strings.Contains(src, ":")
	dstRemote := strings.Contains(dst, ":")
	if srcRemote == dstRemote {
		_, _ = fmt.Fprintln(inv.Stderr, "scp: 仅支持本地与远端之间的单向传输")
		return 2
	}

	var remoteSpec, localPath string
	upload := dstRemote
	if upload {
		localPath = inv.ResolvePath(src)
		remoteSpec = dst
	} else {
		remoteSpec = src
		localPath = inv.ResolvePath(dst)
	}

	colon := strings.Index(remoteSpec, ":")
	opts.user, opts.host = parseUserHost(remoteSpec[:colon])
	remotePath := remoteSpec[colon+1:]

	sshClient, err := dialSSH(inv, opts)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "scp: SSH 连接失败: %v\n", err)
		return 1
	}
	defer sshClient.Close()

	sc, err := sftp.NewClient(sshClient)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "scp: 初始化 SFTP 失败: %v\n", err)
		return 1
	}
	defer sc.Close()

	scpDone := make(chan struct{})
	defer close(scpDone)
	go func() {
		select {
		case <-inv.Ctx.Done():
			_ = sc.Close()
			_ = sshClient.Close()
		case <-scpDone:
		}
	}()

	if upload {
		lf, err := os.Open(localPath)
		if err != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "scp: 打开本地文件失败: %v\n", err)
			return 1
		}
		defer lf.Close()
		if strings.HasSuffix(remotePath, "/") {
			remotePath = path.Join(remotePath, filepath.Base(localPath))
		} else if st, sErr := sc.Stat(remotePath); sErr == nil && st.IsDir() {
			remotePath = path.Join(remotePath, filepath.Base(localPath))
		}
		rf, err := sc.Create(remotePath)
		if err != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "scp: 创建远端文件失败: %v\n", err)
			return 1
		}
		defer rf.Close()
		n, err := io.Copy(rf, lf)
		if err != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "scp: 上传失败: %v\n", err)
			return 1
		}
		_, _ = fmt.Fprintf(inv.Stdout, "已上传 %s -> %s (%d bytes)\n", filepath.Base(localPath), remotePath, n)
		return 0
	}

	rf, err := sc.Open(remotePath)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "scp: 打开远端文件失败: %v\n", err)
		return 1
	}
	defer rf.Close()
	if st, sErr := os.Stat(localPath); sErr == nil && st.IsDir() {
		localPath = filepath.Join(localPath, path.Base(remotePath))
	}
	lf, err := os.Create(localPath)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "scp: 创建本地文件失败: %v\n", err)
		return 1
	}
	defer lf.Close()
	n, err := io.Copy(lf, rf)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "scp: 下载失败: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintf(inv.Stdout, "已下载 %s -> %s (%d bytes)\n", remotePath, localPath, n)
	return 0
}

func runSftp(inv *Invocation) int {
	opts := sshCommonOpts{port: 22}
	var positional []string
	for i := 0; i < len(inv.Args); i++ {
		a := inv.Args[i]
		switch a {
		case "-h", "--help":
			_, _ = fmt.Fprintln(inv.Stdout, "用法: sftp [-P port] [-i keyfile] [user@]host（交互支持 ls/cd/pwd/get/put/rm/mkdir/quit）")
			return 0
		case "-P", "-p":
			if i+1 < len(inv.Args) {
				i++
				opts.port, _ = strconv.Atoi(inv.Args[i])
			}
		case "-i":
			if i+1 < len(inv.Args) {
				i++
				opts.identityFile = inv.Args[i]
			}
		default:
			positional = append(positional, a)
		}
	}
	if len(positional) == 0 {
		_, _ = fmt.Fprintln(inv.Stderr, "sftp: 缺少目标主机")
		return 2
	}
	opts.user, opts.host = parseUserHost(positional[0])

	sshClient, err := dialSSH(inv, opts)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "sftp: 连接失败: %v\n", err)
		return 1
	}
	defer sshClient.Close()

	sc, err := sftp.NewClient(sshClient)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "sftp: 启动 SFTP 失败: %v\n", err)
		return 1
	}
	defer sc.Close()

	sftpDone := make(chan struct{})
	defer close(sftpDone)
	go func() {
		select {
		case <-inv.Ctx.Done():
			_ = sc.Close()
			_ = sshClient.Close()
		case <-sftpDone:
		}
	}()

	remoteCwd, err := sc.Getwd()
	if err != nil {
		remoteCwd = "/"
	}
	reader := bufio.NewScanner(inv.Stdin)
	for {
		if inv.Ctx.Err() != nil {
			return 130
		}
		_, _ = fmt.Fprint(inv.Stdout, "sftp> ")
		if !reader.Scan() {
			if inv.Ctx.Err() != nil {
				return 130
			}
			break
		}
		fields := strings.Fields(strings.TrimSpace(reader.Text()))
		if len(fields) == 0 {
			continue
		}
		switch fields[0] {
		case "quit", "exit", "bye":
			return 0
		case "pwd":
			_, _ = fmt.Fprintln(inv.Stdout, remoteCwd)
		case "cd":
			if len(fields) < 2 {
				continue
			}
			next := fields[1]
			if !strings.HasPrefix(next, "/") {
				next = path.Join(remoteCwd, next)
			}
			if st, e := sc.Stat(next); e != nil || !st.IsDir() {
				_, _ = fmt.Fprintf(inv.Stderr, "sftp: 无法进入目录 %s\n", next)
			} else {
				remoteCwd = path.Clean(next)
			}
		case "ls":
			target := remoteCwd
			if len(fields) >= 2 {
				target = fields[1]
				if !strings.HasPrefix(target, "/") {
					target = path.Join(remoteCwd, target)
				}
			}
			entries, e := sc.ReadDir(target)
			if e != nil {
				_, _ = fmt.Fprintf(inv.Stderr, "sftp: %v\n", e)
				continue
			}
			for _, ent := range entries {
				_, _ = fmt.Fprintf(inv.Stdout, "%s\t%10d\t%s\n", ent.Mode().String(), ent.Size(), ent.Name())
			}
		case "get":
			if len(fields) < 2 {
				_, _ = fmt.Fprintln(inv.Stderr, "用法: get <remote> [local]")
				continue
			}
			rp := fields[1]
			if !strings.HasPrefix(rp, "/") {
				rp = path.Join(remoteCwd, rp)
			}
			lp := inv.ResolvePath(path.Base(rp))
			if len(fields) >= 3 {
				lp = inv.ResolvePath(fields[2])
			}
			if rf, e := sc.Open(rp); e == nil {
				if lf, le := os.Create(lp); le == nil {
					n, _ := io.Copy(lf, rf)
					_ = lf.Close()
					_, _ = fmt.Fprintf(inv.Stdout, "已下载 %d bytes -> %s\n", n, lp)
				} else {
					_, _ = fmt.Fprintf(inv.Stderr, "sftp: %v\n", le)
				}
				_ = rf.Close()
			} else {
				_, _ = fmt.Fprintf(inv.Stderr, "sftp: %v\n", e)
			}
		case "put":
			if len(fields) < 2 {
				_, _ = fmt.Fprintln(inv.Stderr, "用法: put <local> [remote]")
				continue
			}
			lp := inv.ResolvePath(fields[1])
			rp := path.Join(remoteCwd, filepath.Base(lp))
			if len(fields) >= 3 {
				rp = fields[2]
				if !strings.HasPrefix(rp, "/") {
					rp = path.Join(remoteCwd, rp)
				}
			}
			if lf, e := os.Open(lp); e == nil {
				if rf, re := sc.Create(rp); re == nil {
					n, _ := io.Copy(rf, lf)
					_ = rf.Close()
					_, _ = fmt.Fprintf(inv.Stdout, "已上传 %d bytes -> %s\n", n, rp)
				} else {
					_, _ = fmt.Fprintf(inv.Stderr, "sftp: %v\n", re)
				}
				_ = lf.Close()
			} else {
				_, _ = fmt.Fprintf(inv.Stderr, "sftp: %v\n", e)
			}
		case "rm":
			if len(fields) >= 2 {
				rp := fields[1]
				if !strings.HasPrefix(rp, "/") {
					rp = path.Join(remoteCwd, rp)
				}
				if e := sc.Remove(rp); e != nil {
					_, _ = fmt.Fprintf(inv.Stderr, "sftp: %v\n", e)
				}
			}
		case "mkdir":
			if len(fields) >= 2 {
				rp := fields[1]
				if !strings.HasPrefix(rp, "/") {
					rp = path.Join(remoteCwd, rp)
				}
				if e := sc.Mkdir(rp); e != nil {
					_, _ = fmt.Fprintf(inv.Stderr, "sftp: %v\n", e)
				}
			}
		default:
			_, _ = fmt.Fprintln(inv.Stderr, "支持命令: ls, cd, pwd, get, put, rm, mkdir, quit")
		}
	}
	return 0
}

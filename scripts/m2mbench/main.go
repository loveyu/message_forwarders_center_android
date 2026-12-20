package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/csv"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

const streamBufSize = 64 * 1024

var zeroBuf = make([]byte, streamBufSize)

// ── CLI 入口 ──

func main() {
	if len(os.Args) < 2 {
		printUsage()
		os.Exit(1)
	}
	sub := os.Args[1]
	switch sub {
	case "serve":
		cmdServe(os.Args[2:])
	case "bench":
		cmdBench(os.Args[2:])
	case "run":
		cmdRun(os.Args[2:])
	case "remap":
		cmdRemap(os.Args[2:])
	case "-h", "--help", "help":
		printUsage()
	default:
		fmt.Fprintf(os.Stderr, "未知子命令: %s\n", sub)
		printUsage()
		os.Exit(1)
	}
}

func printUsage() {
	fmt.Println(`用法:
  m2mbench serve [-addr 127.0.0.1:18080]
  m2mbench remap [-socks 127.0.0.1:18085] [-yaml-addr 127.0.0.1:18086] [-upstream 127.0.0.1:18080]
  m2mbench bench [选项]
  m2mbench run   [选项]   (内置启动本地 HTTP 服务端，依次跑 direct / http / socks5h)

常用选项 (bench / run):
  -target string       测速目标基地址 (默认 http://127.0.0.1:18080)
  -proxy string        bench 指定代理: 空(直连) / http://... / socks5h://...
  -proxy-addr string   run 指定 m2m mixed-port 地址 (默认 127.0.0.1:17890)
  -mode string         all | download | upload | short (默认 all)
  -mb int              单次上下行大小 MB (默认 64)
  -c int               短连接并发数 (默认 32)
  -n int               短连接每轮总请求数 (默认 2000)
  -keepalive           短连接测试启用 keep-alive (默认 false，测短连接建连/回收)
  -rounds int          压测轮数 (默认 3，泄漏测试建议 5~10)
  -cooldown int        每轮后静置秒数 (默认 15，泄漏测试建议 30~60)
  -pkg string          m2m 主进程包名 (默认 info.loveyu.mfca.debug)
  -bridge string       vpnbridge 进程匹配关键词 (默认 vpnbridge)
  -dumpsys             采集 dumpsys meminfo (默认 true，仅 Android shell 有效)
  -csv string          将采样结果写入 CSV 文件路径`)
}

// ── 测速服务端 ──

func newBenchMux() *http.ServeMux {
	mux := http.NewServeMux()
	mux.HandleFunc("/ping", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/plain")
		_, _ = w.Write([]byte("ok"))
	})
	mux.HandleFunc("/download", func(w http.ResponseWriter, r *http.Request) {
		mb := 64
		if v := r.URL.Query().Get("mb"); v != "" {
			if n, err := strconv.Atoi(v); err == nil && n > 0 && n <= 4096 {
				mb = n
			}
		}
		total := int64(mb) * 1024 * 1024
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Content-Length", strconv.FormatInt(total, 10))
		// 复用全局只读 buffer，避免服务端自身分配内存干扰采样
		remaining := total
		for remaining > 0 {
			chunk := int64(len(zeroBuf))
			if remaining < chunk {
				chunk = remaining
			}
			n, err := w.Write(zeroBuf[:chunk])
			remaining -= int64(n)
			if err != nil {
				return
			}
		}
	})
	mux.HandleFunc("/upload", func(w http.ResponseWriter, r *http.Request) {
		n, err := io.Copy(io.Discard, r.Body)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		w.Header().Set("Content-Type", "text/plain")
		_, _ = fmt.Fprintf(w, "%d", n)
	})
	return mux
}

func startLocalServer(addr string) (*http.Server, net.Listener, error) {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, nil, err
	}
	srv := &http.Server{
		Handler:           newBenchMux(),
		ReadHeaderTimeout: 10 * time.Second,
	}
	go func() {
		if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			fmt.Fprintf(os.Stderr, "[server] 异常退出: %v\n", err)
		}
	}()
	return srv, ln, nil
}

func cmdServe(args []string) {
	fs := flag.NewFlagSet("serve", flag.ExitOnError)
	addr := fs.String("addr", "127.0.0.1:18080", "监听地址")
	_ = fs.Parse(args)

	srv, ln, err := startLocalServer(*addr)
	if err != nil {
		fmt.Fprintf(os.Stderr, "启动服务失败: %v\n", err)
		os.Exit(1)
	}
	fmt.Printf("[server] 已启动: http://%s (/ping, /download?mb=64, /upload)\n", ln.Addr().String())
	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	_ = srv.Shutdown(ctx)
}

// cmdRemap 启动本地 SOCKS5 转发服务（将任意 CONNECT 重定向到 upstream，如 BenchServer）
// 并提供 /bench.yaml 供 FlowGate 临时拉取。
func cmdRemap(args []string) {
	fs := flag.NewFlagSet("remap", flag.ExitOnError)
	socksAddr := fs.String("socks", "127.0.0.1:18085", "SOCKS5 监听地址")
	yamlAddr := fs.String("yaml-addr", "127.0.0.1:18086", "bench.yaml HTTP 监听地址")
	upstream := fs.String("upstream", "127.0.0.1:18080", "BenchServer 上游地址")
	matchCIDR := fs.String("cidr", "198.18.0.100/32", "命中规则的目标 CIDR")
	_ = fs.Parse(args)

	_, sPort, _ := net.SplitHostPort(*socksAddr)
	benchYAML := fmt.Sprintf(`mixed-port: 47890
mode: rule
log-level: warning
proxies:
  - name: bench-local
    type: socks5
    server: 127.0.0.1
    port: %s
proxy-groups:
  - name: BENCH
    type: select
    proxies:
      - bench-local
      - DIRECT
rules:
  - IP-CIDR,%s,bench-local,no-resolve
  - MATCH,DIRECT
`, sPort, *matchCIDR)

	mux := http.NewServeMux()
	mux.HandleFunc("/bench.yaml", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/yaml; charset=utf-8")
		_, _ = w.Write([]byte(benchYAML))
	})
	yamlLn, err := net.Listen("tcp", *yamlAddr)
	if err != nil {
		fmt.Fprintf(os.Stderr, "启动 YAML 服务失败: %v\n", err)
		os.Exit(1)
	}
	go func() {
		_ = http.Serve(yamlLn, mux)
	}()

	ln, err := net.Listen("tcp", *socksAddr)
	if err != nil {
		fmt.Fprintf(os.Stderr, "启动 SOCKS5 转发失败: %v\n", err)
		os.Exit(1)
	}
	fmt.Printf("[remap] SOCKS5=%s -> upstream=%s | YAML=http://%s/bench.yaml\n", *socksAddr, *upstream, *yamlAddr)
	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		<-sigCh
		_ = ln.Close()
		_ = yamlLn.Close()
	}()

	for {
		conn, err := ln.Accept()
		if err != nil {
			break
		}
		go handleSocks5Remap(conn, *upstream)
	}
}

func handleSocks5Remap(client net.Conn, upstream string) {
	defer client.Close()
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(client, hdr); err != nil || hdr[0] != 0x05 {
		return
	}
	methods := make([]byte, hdr[1])
	if _, err := io.ReadFull(client, methods); err != nil {
		return
	}
	// 无需认证
	if _, err := client.Write([]byte{0x05, 0x00}); err != nil {
		return
	}
	req := make([]byte, 4)
	if _, err := io.ReadFull(client, req); err != nil || req[0] != 0x05 || req[1] != 0x01 {
		return
	}
	var addrLen int
	switch req[3] {
	case 0x01:
		addrLen = 4
	case 0x04:
		addrLen = 16
	case 0x03:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(client, lb); err != nil {
			return
		}
		addrLen = int(lb[0])
	default:
		return
	}
	skip := make([]byte, addrLen+2)
	if _, err := io.ReadFull(client, skip); err != nil {
		return
	}

	target, err := net.DialTimeout("tcp", upstream, 5*time.Second)
	if err != nil {
		_, _ = client.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	defer target.Close()
	if _, err := client.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}

	const idleTimeout = 60 * time.Second
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		buf := make([]byte, streamBufSize)
		for {
			_ = src.SetReadDeadline(time.Now().Add(idleTimeout))
			n, err := src.Read(buf)
			if n > 0 {
				_ = dst.SetWriteDeadline(time.Now().Add(idleTimeout))
				if _, wErr := dst.Write(buf[:n]); wErr != nil {
					break
				}
			}
			if err != nil {
				break
			}
		}
		if tc, ok := dst.(*net.TCPConn); ok {
			_ = tc.CloseWrite()
		}
		done <- struct{}{}
	}
	go cp(target, client)
	go cp(client, target)
	<-done
	<-done
}

// ── 配置结构 ──

type benchOpts struct {
	target    string
	proxy     string
	mode      string
	mb        int
	conc      int
	numReqs   int
	keepAlive bool
	rounds    int
	cooldown  int
	pkg       string
	bridge    string
	dumpsys   bool
	csvPath   string
}

func bindBenchFlags(fs *flag.FlagSet, o *benchOpts, includeProxy bool) {
	fs.StringVar(&o.target, "target", "http://127.0.0.1:18080", "测速目标基地址")
	if includeProxy {
		fs.StringVar(&o.proxy, "proxy", "", "代理地址: 空(直连) / http://... / socks5h://...")
	}
	fs.StringVar(&o.mode, "mode", "all", "all | download | upload | short")
	fs.IntVar(&o.mb, "mb", 64, "单次上下行大小 MB")
	fs.IntVar(&o.conc, "c", 32, "短连接并发数")
	fs.IntVar(&o.numReqs, "n", 2000, "短连接每轮总请求数")
	fs.BoolVar(&o.keepAlive, "keepalive", false, "短连接测试启用 keep-alive")
	fs.IntVar(&o.rounds, "rounds", 3, "压测轮数")
	fs.IntVar(&o.cooldown, "cooldown", 15, "每轮后静置秒数")
	fs.StringVar(&o.pkg, "pkg", "info.loveyu.mfca.debug", "m2m 主进程包名")
	fs.StringVar(&o.bridge, "bridge", "vpnbridge", "vpnbridge 进程匹配关键词")
	fs.BoolVar(&o.dumpsys, "dumpsys", true, "是否采集 dumpsys meminfo")
	fs.StringVar(&o.csvPath, "csv", "", "CSV 输出文件路径")
}

func cmdBench(args []string) {
	var opts benchOpts
	fs := flag.NewFlagSet("bench", flag.ExitOnError)
	bindBenchFlags(fs, &opts, true)
	_ = fs.Parse(args)

	if err := runBenchSuite(opts, nil); err != nil {
		fmt.Fprintf(os.Stderr, "压测失败: %v\n", err)
		os.Exit(1)
	}
}

func cmdRun(args []string) {
	var opts benchOpts
	fs := flag.NewFlagSet("run", flag.ExitOnError)
	proxyAddr := fs.String("proxy-addr", "127.0.0.1:17890", "m2m mixed-port 地址")
	addr := fs.String("addr", "127.0.0.1:18080", "内置测速服务监听地址")
	bindBenchFlags(fs, &opts, false)
	_ = fs.Parse(args)

	srv, ln, err := startLocalServer(*addr)
	if err != nil {
		fmt.Fprintf(os.Stderr, "启动内置测速服务失败: %v\n", err)
		os.Exit(1)
	}
	defer func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
	}()

	target := "http://" + ln.Addr().String()
	opts.target = target
	fmt.Printf("[run] 内置测速服务: %s | 代理端口: %s | rounds=%d cooldown=%ds\n",
		target, *proxyAddr, opts.rounds, opts.cooldown)

	var csvW *csv.Writer
	var csvFile *os.File
	if opts.csvPath != "" {
		csvFile, csvW, err = openCSV(opts.csvPath)
		if err != nil {
			fmt.Fprintf(os.Stderr, "打开 CSV 失败: %v\n", err)
			os.Exit(1)
		}
		defer func() {
			csvW.Flush()
			_ = csvFile.Close()
		}()
	}

	profiles := []struct {
		label string
		proxy string
	}{
		{"direct", ""},
		{"http", "http://" + *proxyAddr},
		{"socks5h", "socks5h://" + *proxyAddr},
	}

	for _, p := range profiles {
		fmt.Printf("\n========== [%s] proxy=%s ==========\n", p.label, orNone(p.proxy))
		cur := opts
		cur.proxy = p.proxy
		cur.csvPath = ""
		if err := runBenchSuite(cur, csvW); err != nil {
			fmt.Fprintf(os.Stderr, "[%s] 执行失败: %v\n", p.label, err)
		}
	}
}

func orNone(s string) string {
	if s == "" {
		return "none"
	}
	return s
}

// ── HTTP / SOCKS5 客户端 ──

func newHTTPClient(proxyRaw string, keepAlive bool) (*http.Client, error) {
	tr := &http.Transport{
		DisableKeepAlives:   !keepAlive,
		MaxIdleConns:        128,
		MaxIdleConnsPerHost: 128,
		IdleConnTimeout:     30 * time.Second,
	}
	if proxyRaw != "" {
		u, err := url.Parse(proxyRaw)
		if err != nil {
			return nil, fmt.Errorf("无效代理地址 %q: %w", proxyRaw, err)
		}
		switch strings.ToLower(u.Scheme) {
		case "http", "https":
			tr.Proxy = http.ProxyURL(u)
		case "socks5", "socks5h":
			proxyAddr := u.Host
			var authUser, authPass string
			if u.User != nil {
				authUser = u.User.Username()
				authPass, _ = u.User.Password()
			}
			tr.Proxy = nil
			tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
				return dialSOCKS5(ctx, proxyAddr, addr, authUser, authPass)
			}
		default:
			return nil, fmt.Errorf("不支持的代理协议: %s", u.Scheme)
		}
	}
	return &http.Client{
		Transport: tr,
		Timeout:   120 * time.Second,
	}, nil
}

// dialSOCKS5 最小无依赖 SOCKS5 拨号器，域名直接走 ATYP=0x03（等同 socks5h）。
func dialSOCKS5(ctx context.Context, proxyAddr, targetAddr, user, pass string) (net.Conn, error) {
	host, portStr, err := net.SplitHostPort(targetAddr)
	if err != nil {
		return nil, err
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		return nil, err
	}
	var d net.Dialer
	conn, err := d.DialContext(ctx, "tcp", proxyAddr)
	if err != nil {
		return nil, err
	}
	ok := false
	defer func() {
		if !ok {
			_ = conn.Close()
		}
	}()

	if deadline, has := ctx.Deadline(); has {
		_ = conn.SetDeadline(deadline)
	}
	// 握手：无认证或用户名密码
	if user != "" {
		_, err = conn.Write([]byte{0x05, 0x02, 0x00, 0x02})
	} else {
		_, err = conn.Write([]byte{0x05, 0x01, 0x00})
	}
	if err != nil {
		return nil, err
	}
	resp := make([]byte, 2)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return nil, err
	}
	if resp[0] != 0x05 {
		return nil, fmt.Errorf("SOCKS5 版本异常: %d", resp[0])
	}
	switch resp[1] {
	case 0x00:
	case 0x02:
		if len(user) > 255 || len(pass) > 255 {
			return nil, errors.New("SOCKS5 认证信息过长")
		}
		buf := make([]byte, 0, 3+len(user)+len(pass))
		buf = append(buf, 0x01, byte(len(user)))
		buf = append(buf, user...)
		buf = append(buf, byte(len(pass)))
		buf = append(buf, pass...)
		if _, err := conn.Write(buf); err != nil {
			return nil, err
		}
		authResp := make([]byte, 2)
		if _, err := io.ReadFull(conn, authResp); err != nil {
			return nil, err
		}
		if authResp[1] != 0x00 {
			return nil, errors.New("SOCKS5 用户名/密码认证失败")
		}
	default:
		return nil, fmt.Errorf("SOCKS5 拒绝认证方式: %d", resp[1])
	}

	// CONNECT 请求
	req := make([]byte, 0, 7+len(host))
	req = append(req, 0x05, 0x01, 0x00)
	if ip := net.ParseIP(host); ip != nil {
		if ip4 := ip.To4(); ip4 != nil {
			req = append(req, 0x01)
			req = append(req, ip4...)
		} else {
			req = append(req, 0x04)
			req = append(req, ip.To16()...)
		}
	} else {
		if len(host) > 255 {
			return nil, errors.New("目标域名过长")
		}
		req = append(req, 0x03, byte(len(host)))
		req = append(req, host...)
	}
	var pb [2]byte
	binary.BigEndian.PutUint16(pb[:], uint16(port))
	req = append(req, pb[:]...)
	if _, err := conn.Write(req); err != nil {
		return nil, err
	}

	hdr := make([]byte, 4)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		return nil, err
	}
	if hdr[0] != 0x05 || hdr[1] != 0x00 {
		return nil, fmt.Errorf("SOCKS5 CONNECT 失败: rep=%d", hdr[1])
	}
	var skipLen int
	switch hdr[3] {
	case 0x01:
		skipLen = 4 + 2
	case 0x04:
		skipLen = 16 + 2
	case 0x03:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(conn, lb); err != nil {
			return nil, err
		}
		skipLen = int(lb[0]) + 2
	default:
		return nil, fmt.Errorf("SOCKS5 未知 ATYP: %d", hdr[3])
	}
	skip := make([]byte, skipLen)
	if _, err := io.ReadFull(conn, skip); err != nil {
		return nil, err
	}
	_ = conn.SetDeadline(time.Time{})
	ok = true
	return conn, nil
}

// ── 压测逻辑 ──

type roundMetrics struct {
	dlMBs    float64
	ulMBs    float64
	qps      float64
	p50Ms    float64
	p95Ms    float64
	p99Ms    float64
	errors   int64
}

func runBenchSuite(opts benchOpts, extCSV *csv.Writer) error {
	csvW := extCSV
	if csvW == nil && opts.csvPath != "" {
		f, w, err := openCSV(opts.csvPath)
		if err != nil {
			return err
		}
		defer func() {
			w.Flush()
			_ = f.Close()
		}()
		csvW = w
	}

	label := "direct"
	if opts.proxy != "" {
		if u, err := url.Parse(opts.proxy); err == nil && u.Scheme != "" {
			label = strings.ToLower(u.Scheme)
		} else {
			label = opts.proxy
		}
	}

	recordSample("baseline", label, 0, opts, roundMetrics{}, csvW)

	for r := 1; r <= opts.rounds; r++ {
		var m roundMetrics
		if opts.mode == "all" || opts.mode == "download" {
			mbps, err := runDownload(opts)
			if err != nil {
				fmt.Printf("  [round %d] download 失败: %v\n", r, err)
			} else {
				m.dlMBs = mbps
			}
		}
		if opts.mode == "all" || opts.mode == "upload" {
			mbps, err := runUpload(opts)
			if err != nil {
				fmt.Printf("  [round %d] upload 失败: %v\n", r, err)
			} else {
				m.ulMBs = mbps
			}
		}
		if opts.mode == "all" || opts.mode == "short" {
			qps, p50, p95, p99, errs, err := runShortReqs(opts)
			if err != nil {
				fmt.Printf("  [round %d] short 失败: %v\n", r, err)
			} else {
				m.qps, m.p50Ms, m.p95Ms, m.p99Ms, m.errors = qps, p50, p95, p99, errs
			}
		}

		fmt.Printf("[round %d/%d %s] DL=%.2f MB/s | UL=%.2f MB/s | QPS=%.1f (P50=%.2fms P95=%.2fms P99=%.2fms err=%d)\n",
			r, opts.rounds, label, m.dlMBs, m.ulMBs, m.qps, m.p50Ms, m.p95Ms, m.p99Ms, m.errors)
		recordSample("after_load", label, r, opts, m, csvW)

		if opts.cooldown > 0 {
			time.Sleep(time.Duration(opts.cooldown) * time.Second)
			recordSample("after_cooldown", label, r, opts, roundMetrics{}, csvW)
		}
	}
	return nil
}

func runDownload(opts benchOpts) (float64, error) {
	cli, err := newHTTPClient(opts.proxy, true)
	if err != nil {
		return 0, err
	}
	defer cli.CloseIdleConnections()

	target := strings.TrimRight(opts.target, "/") + "/download?mb=" + strconv.Itoa(opts.mb)
	start := time.Now()
	resp, err := cli.Get(target)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return 0, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	n, err := io.CopyBuffer(io.Discard, resp.Body, make([]byte, streamBufSize))
	if err != nil {
		return 0, err
	}
	elapsed := time.Since(start).Seconds()
	return (float64(n) / (1024 * 1024)) / elapsed, nil
}

type zeroReader struct {
	remaining int64
}

func (z *zeroReader) Read(p []byte) (int, error) {
	if z.remaining <= 0 {
		return 0, io.EOF
	}
	n := int64(len(p))
	if n > z.remaining {
		n = z.remaining
	}
	// 清零一次避免上传前产生随机 CPU 瓶颈
	clear(p[:n])
	z.remaining -= n
	return int(n), nil
}

func runUpload(opts benchOpts) (float64, error) {
	cli, err := newHTTPClient(opts.proxy, true)
	if err != nil {
		return 0, err
	}
	defer cli.CloseIdleConnections()

	total := int64(opts.mb) * 1024 * 1024
	target := strings.TrimRight(opts.target, "/") + "/upload"
	req, err := http.NewRequest(http.MethodPost, target, &zeroReader{remaining: total})
	if err != nil {
		return 0, err
	}
	req.ContentLength = total
	start := time.Now()
	resp, err := cli.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	if resp.StatusCode != http.StatusOK {
		return 0, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	elapsed := time.Since(start).Seconds()
	return (float64(total) / (1024 * 1024)) / elapsed, nil
}

func runShortReqs(opts benchOpts) (qps, p50, p95, p99 float64, errCount int64, err error) {
	cli, err := newHTTPClient(opts.proxy, opts.keepAlive)
	if err != nil {
		return 0, 0, 0, 0, 0, err
	}
	defer cli.CloseIdleConnections()

	target := strings.TrimRight(opts.target, "/") + "/ping"
	jobs := make(chan struct{}, opts.conc*2)
	latencies := make([]float64, 0, opts.numReqs)
	var latMu sync.Mutex
	var errs atomic.Int64
	var okCount atomic.Int64

	start := time.Now()
	var wg sync.WaitGroup
	for i := 0; i < opts.conc; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for range jobs {
				t0 := time.Now()
				resp, reqErr := cli.Get(target)
				if reqErr != nil {
					errs.Add(1)
					continue
				}
				_, _ = io.ReadAll(resp.Body)
				_ = resp.Body.Close()
				if resp.StatusCode != http.StatusOK {
					errs.Add(1)
					continue
				}
				ms := float64(time.Since(t0).Microseconds()) / 1000.0
				okCount.Add(1)
				latMu.Lock()
				latencies = append(latencies, ms)
				latMu.Unlock()
			}
		}()
	}
	for i := 0; i < opts.numReqs; i++ {
		jobs <- struct{}{}
	}
	close(jobs)
	wg.Wait()
	elapsed := time.Since(start).Seconds()

	if len(latencies) > 0 {
		sort.Float64s(latencies)
		p50 = percentile(latencies, 0.50)
		p95 = percentile(latencies, 0.95)
		p99 = percentile(latencies, 0.99)
	}
	if elapsed > 0 {
		qps = float64(okCount.Load()) / elapsed
	}
	return qps, p50, p95, p99, errs.Load(), nil
}

func percentile(sorted []float64, p float64) float64 {
	if len(sorted) == 0 {
		return 0
	}
	idx := int(float64(len(sorted)-1) * p)
	return sorted[idx]
}

// ── 进程内存与 FD 采样 ──

type procSample struct {
	pid        int
	vmRSSKB    int64
	vmHWMKB    int64
	vmDataKB   int64
	threads    int
	fdCount    int
	totalPSSKB int64
	javaHeapKB int64
	nativeKB   int64
	unknownKB  int64
}

func findPID(name string) int {
	if name == "" {
		return 0
	}
	// 先试 pidof（Android / toybox 原生支持）
	if out, err := exec.Command("pidof", name).Output(); err == nil {
		fields := strings.Fields(string(out))
		if len(fields) > 0 {
			if pid, err := strconv.Atoi(fields[0]); err == nil {
				return pid
			}
		}
	}
	// 兜底扫 /proc/<pid>/cmdline，兼容匹配 libvpnbridge.so 等命令行参数
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return 0
	}
	for _, e := range entries {
		if !e.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(e.Name())
		if err != nil {
			continue
		}
		raw, err := os.ReadFile(filepath.Join("/proc", e.Name(), "cmdline"))
		if err != nil {
			continue
		}
		cmd := string(bytes.ReplaceAll(raw, []byte{0}, []byte{' '}))
		if strings.Contains(cmd, name) {
			return pid
		}
	}
	return 0
}

func sampleProc(pid int, dumpsysPkg string) procSample {
	s := procSample{pid: pid, fdCount: -1}
	if pid <= 0 {
		return s
	}
	statusPath := filepath.Join("/proc", strconv.Itoa(pid), "status")
	if f, err := os.Open(statusPath); err == nil {
		sc := bufio.NewScanner(f)
		for sc.Scan() {
			line := sc.Text()
			switch {
			case strings.HasPrefix(line, "VmRSS:"):
				s.vmRSSKB = parseKB(line)
			case strings.HasPrefix(line, "VmHWM:"):
				s.vmHWMKB = parseKB(line)
			case strings.HasPrefix(line, "VmData:"):
				s.vmDataKB = parseKB(line)
			case strings.HasPrefix(line, "Threads:"):
				fields := strings.Fields(line)
				if len(fields) >= 2 {
					s.threads, _ = strconv.Atoi(fields[1])
				}
			}
		}
		_ = f.Close()
	}
	if entries, err := os.ReadDir(filepath.Join("/proc", strconv.Itoa(pid), "fd")); err == nil {
		s.fdCount = len(entries)
	}
	if dumpsysPkg != "" {
		pss, java, native, unk := queryDumpsysMeminfo(dumpsysPkg)
		s.totalPSSKB = pss
		s.javaHeapKB = java
		s.nativeKB = native
		s.unknownKB = unk
	}
	return s
}

func parseKB(line string) int64 {
	fields := strings.Fields(line)
	if len(fields) < 2 {
		return 0
	}
	v, _ := strconv.ParseInt(fields[1], 10, 64)
	return v
}

func queryDumpsysMeminfo(pkg string) (totalPSS, javaHeap, nativeHeap, unknown int64) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "dumpsys", "meminfo", pkg).Output()
	if err != nil {
		return 0, 0, 0, 0
	}
	sc := bufio.NewScanner(bytes.NewReader(out))
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		switch {
		case strings.HasPrefix(line, "TOTAL PSS:"):
			totalPSS = firstIntAfterColon(line)
		case strings.HasPrefix(line, "Java Heap:"):
			javaHeap = firstIntAfterColon(line)
		case strings.HasPrefix(line, "Native Heap:"):
			nativeHeap = firstIntAfterColon(line)
		case strings.HasPrefix(line, "Unknown "):
			// App Summary 或旧格式下的 Unknown 行
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				if v, err := strconv.ParseInt(fields[1], 10, 64); err == nil {
					unknown = v
				}
			}
		}
	}
	return totalPSS, javaHeap, nativeHeap, unknown
}

func firstIntAfterColon(line string) int64 {
	idx := strings.IndexByte(line, ':')
	if idx < 0 {
		return 0
	}
	fields := strings.Fields(line[idx+1:])
	if len(fields) == 0 {
		return 0
	}
	v, _ := strconv.ParseInt(fields[0], 10, 64)
	return v
}

func openCSV(path string) (*os.File, *csv.Writer, error) {
	f, err := os.Create(path)
	if err != nil {
		return nil, nil, err
	}
	w := csv.NewWriter(f)
	_ = w.Write([]string{
		"ts", "phase", "label", "round",
		"dl_mbs", "ul_mbs", "qps", "p50_ms", "p95_ms", "p99_ms", "errors",
		"m2m_pid", "m2m_rss_kb", "m2m_hwm_kb", "m2m_threads", "m2m_fd",
		"m2m_pss_kb", "m2m_java_kb", "m2m_native_kb", "m2m_unknown_kb",
		"bridge_pid", "bridge_rss_kb", "bridge_hwm_kb", "bridge_data_kb", "bridge_threads", "bridge_fd",
	})
	w.Flush()
	return f, w, nil
}

func recordSample(phase, label string, round int, opts benchOpts, m roundMetrics, csvW *csv.Writer) {
	m2mPID := findPID(opts.pkg)
	bridgePID := findPID(opts.bridge)
	dsPkg := ""
	if opts.dumpsys {
		dsPkg = opts.pkg
	}
	m2m := sampleProc(m2mPID, dsPkg)
	br := sampleProc(bridgePID, "")

	fmt.Printf("  [%s r=%d %s] m2m(pid=%d rss=%dKB pss=%dKB java=%dKB native=%dKB unk=%dKB thr=%d fd=%d) | bridge(pid=%d rss=%dKB data=%dKB thr=%d fd=%d)\n",
		phase, round, label,
		m2m.pid, m2m.vmRSSKB, m2m.totalPSSKB, m2m.javaHeapKB, m2m.nativeKB, m2m.unknownKB, m2m.threads, m2m.fdCount,
		br.pid, br.vmRSSKB, br.vmDataKB, br.threads, br.fdCount)

	if csvW != nil {
		_ = csvW.Write([]string{
			time.Now().Format(time.RFC3339),
			phase, label, strconv.Itoa(round),
			fmt.Sprintf("%.2f", m.dlMBs),
			fmt.Sprintf("%.2f", m.ulMBs),
			fmt.Sprintf("%.1f", m.qps),
			fmt.Sprintf("%.2f", m.p50Ms),
			fmt.Sprintf("%.2f", m.p95Ms),
			fmt.Sprintf("%.2f", m.p99Ms),
			strconv.FormatInt(m.errors, 10),
			strconv.Itoa(m2m.pid),
			strconv.FormatInt(m2m.vmRSSKB, 10),
			strconv.FormatInt(m2m.vmHWMKB, 10),
			strconv.Itoa(m2m.threads),
			strconv.Itoa(m2m.fdCount),
			strconv.FormatInt(m2m.totalPSSKB, 10),
			strconv.FormatInt(m2m.javaHeapKB, 10),
			strconv.FormatInt(m2m.nativeKB, 10),
			strconv.FormatInt(m2m.unknownKB, 10),
			strconv.Itoa(br.pid),
			strconv.FormatInt(br.vmRSSKB, 10),
			strconv.FormatInt(br.vmHWMKB, 10),
			strconv.FormatInt(br.vmDataKB, 10),
			strconv.Itoa(br.threads),
			strconv.Itoa(br.fdCount),
		})
		csvW.Flush()
	}
}

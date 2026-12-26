package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/coder/websocket"
	"github.com/miekg/dns"
)

func runDig(inv *Invocation) int {
	server := "223.5.5.5:53"
	short := false
	qtype := dns.TypeA
	domain := ""

	for _, a := range inv.Args {
		switch {
		case a == "-h" || a == "--help":
			_, _ = fmt.Fprintln(inv.Stdout, "用法: dig [@server] [+short] <domain> [A|AAAA|CNAME|MX|TXT|NS|SRV|PTR]")
			return 0
		case strings.HasPrefix(a, "@"):
			s := strings.TrimPrefix(a, "@")
			if !strings.Contains(s, ":") {
				s += ":53"
			}
			server = s
		case a == "+short":
			short = true
		default:
			if t, ok := dns.StringToType[strings.ToUpper(a)]; ok && domain != "" {
				qtype = t
			} else if domain == "" {
				domain = a
			}
		}
	}
	if domain == "" {
		_, _ = fmt.Fprintln(inv.Stderr, "dig: 请指定域名，例如 dig @1.1.1.1 example.com AAAA")
		return 2
	}

	m := new(dns.Msg)
	m.SetQuestion(dns.Fqdn(domain), qtype)
	m.RecursionDesired = true

	client := &dns.Client{Timeout: 8 * time.Second}
	resp, rtt, err := client.ExchangeContext(inv.Ctx, m, server)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "dig: 查询失败 (%s): %v\n", server, err)
		return 1
	}

	if short {
		for _, ans := range resp.Answer {
			parts := strings.SplitN(ans.String(), "\t", 5)
			if len(parts) == 5 {
				_, _ = fmt.Fprintln(inv.Stdout, parts[4])
			} else {
				_, _ = fmt.Fprintln(inv.Stdout, ans.String())
			}
		}
		return 0
	}

	_, _ = fmt.Fprintf(inv.Stdout, "; Server: %s | RTT: %s | Status: %s\n",
		server, rtt.Round(time.Millisecond), dns.RcodeToString[resp.Rcode])
	for _, ans := range resp.Answer {
		_, _ = fmt.Fprintln(inv.Stdout, ans.String())
	}
	return 0
}

func runWs(inv *Invocation) int {
	insecure := false
	headers := http.Header{}
	wsURL := ""

	for i := 0; i < len(inv.Args); i++ {
		switch inv.Args[i] {
		case "-h", "--help":
			_, _ = fmt.Fprintln(inv.Stdout, "用法: ws [-k] [-H 'Key: Value'] <ws://...|wss://...>")
			return 0
		case "-k", "--insecure":
			insecure = true
		case "-H":
			if i+1 < len(inv.Args) {
				i++
				if k, v, ok := strings.Cut(inv.Args[i], ":"); ok {
					headers.Add(strings.TrimSpace(k), strings.TrimSpace(v))
				}
			}
		default:
			if wsURL == "" {
				wsURL = inv.Args[i]
			}
		}
	}
	if wsURL == "" {
		_, _ = fmt.Fprintln(inv.Stderr, "ws: 缺少 WebSocket URL")
		return 2
	}

	tr := inv.NewHTTPTransport(&tls.Config{InsecureSkipVerify: insecure})
	defer tr.CloseIdleConnections()
	httpClient := &http.Client{
		Transport: tr,
	}
	conn, _, err := websocket.Dial(inv.Ctx, wsURL, &websocket.DialOptions{
		HTTPClient: httpClient,
		HTTPHeader: headers,
	})
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "ws: 连接失败: %v\n", err)
		return 1
	}
	defer conn.Close(websocket.StatusNormalClosure, "")
	_, _ = fmt.Fprintf(inv.Stderr, "已连接 %s（输入一行即发送，Ctrl+C 退出）\n", wsURL)

	wsCtx, wsCancel := context.WithCancel(inv.Ctx)
	defer wsCancel()

	errCh := make(chan error, 2)
	go func() {
		for {
			_, data, rErr := conn.Read(wsCtx)
			if rErr != nil {
				errCh <- rErr
				return
			}
			_, _ = fmt.Fprintf(inv.Stdout, "< %s\n", string(data))
		}
	}()
	go func() {
		sc := bufio.NewScanner(inv.Stdin)
		for sc.Scan() {
			if wErr := conn.Write(wsCtx, websocket.MessageText, sc.Bytes()); wErr != nil {
				errCh <- wErr
				return
			}
		}
		if sErr := sc.Err(); sErr != nil {
			errCh <- sErr
			return
		}
		errCh <- io.EOF
	}()

	select {
	case <-inv.Ctx.Done():
		return 0
	case e := <-errCh:
		wsCancel()
		if e != nil && e != io.EOF && inv.Ctx.Err() == nil {
			_, _ = fmt.Fprintf(inv.Stderr, "ws: 连接结束: %v\n", e)
		}
		return 0
	}
}

func runServe(inv *Invocation) int {
	addr := ":8080"
	dir := inv.Cwd

	for i := 0; i < len(inv.Args); i++ {
		switch inv.Args[i] {
		case "-h", "--help":
			_, _ = fmt.Fprintln(inv.Stdout, "用法: serve [-addr :8080] [dir]")
			return 0
		case "-addr", "-l":
			if i+1 < len(inv.Args) {
				i++
				addr = inv.Args[i]
			}
		default:
			dir = inv.ResolvePath(inv.Args[i])
		}
	}

	ln, err := net.Listen("tcp", addr)
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "serve: 监听 %s 失败: %v\n", addr, err)
		return 1
	}
	srv := &http.Server{Handler: http.FileServer(http.Dir(dir))}
	_, _ = fmt.Fprintf(inv.Stdout, "HTTP 文件服务已启动: http://%s -> %s（Ctrl+C 停止）\n", ln.Addr().String(), dir)

	go func() {
		<-inv.Ctx.Done()
		_ = srv.Close()
	}()
	if err := srv.Serve(ln); err != nil && err != http.ErrServerClosed {
		_, _ = fmt.Fprintf(inv.Stderr, "serve: %v\n", err)
		return 1
	}
	return 0
}

func runJwt(inv *Invocation) int {
	token := ""
	if len(inv.Args) > 0 {
		if inv.Args[0] == "-h" || inv.Args[0] == "--help" {
			_, _ = fmt.Fprintln(inv.Stdout, "用法: jwt <token>  或  echo <token> | jwt")
			return 0
		}
		token = strings.TrimSpace(inv.Args[0])
	} else {
		b, _ := io.ReadAll(inv.Stdin)
		token = strings.TrimSpace(string(b))
	}
	token = strings.TrimPrefix(token, "Bearer ")
	parts := strings.Split(token, ".")
	if len(parts) < 2 {
		_, _ = fmt.Fprintln(inv.Stderr, "jwt: 无效 JWT 格式（至少需要 header.payload）")
		return 2
	}
	decodeSeg := func(seg string) (any, error) {
		raw, err := base64.RawURLEncoding.DecodeString(seg)
		if err != nil {
			return nil, err
		}
		var v any
		if err := json.Unmarshal(raw, &v); err != nil {
			return string(raw), nil
		}
		return v, nil
	}
	hdr, err := decodeSeg(parts[0])
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "jwt: header 解码失败: %v\n", err)
		return 1
	}
	payload, err := decodeSeg(parts[1])
	if err != nil {
		_, _ = fmt.Fprintf(inv.Stderr, "jwt: payload 解码失败: %v\n", err)
		return 1
	}

	out := map[string]any{"header": hdr, "payload": payload}
	if pm, ok := payload.(map[string]any); ok {
		if exp, ok := pm["exp"].(float64); ok {
			t := time.Unix(int64(exp), 0)
			out["expiresAt"] = t.Format(time.RFC3339)
			out["expired"] = time.Now().After(t)
		}
	}
	b, _ := json.MarshalIndent(out, "", "  ")
	_, _ = fmt.Fprintln(inv.Stdout, string(b))
	return 0
}

func runTs(inv *Invocation) int {
	if len(inv.Args) == 0 {
		now := time.Now()
		_, _ = fmt.Fprintf(inv.Stdout, "sec:  %d\nms:   %d\niso:  %s\n", now.Unix(), now.UnixMilli(), now.Format(time.RFC3339))
		return 0
	}
	arg := strings.TrimSpace(inv.Args[0])
	if arg == "-h" || arg == "--help" {
		_, _ = fmt.Fprintln(inv.Stdout, "用法: ts [unix秒|unix毫秒|RFC3339/日期字符串]")
		return 0
	}
	if num, err := strconv.ParseInt(arg, 10, 64); err == nil {
		var t time.Time
		if num > 1_000_000_000_000 {
			t = time.UnixMilli(num)
		} else {
			t = time.Unix(num, 0)
		}
		_, _ = fmt.Fprintf(inv.Stdout, "local: %s\nutc:   %s\n", t.Format(time.RFC3339), t.UTC().Format(time.RFC3339))
		return 0
	}
	layouts := []string{
		time.RFC3339,
		"2006-01-02 15:04:05",
		"2006-01-02",
	}
	for _, layout := range layouts {
		if t, err := time.ParseInLocation(layout, strings.Join(inv.Args, " "), time.Local); err == nil {
			_, _ = fmt.Fprintf(inv.Stdout, "sec: %d\nms:  %d\n", t.Unix(), t.UnixMilli())
			return 0
		}
	}
	_, _ = fmt.Fprintf(inv.Stderr, "ts: 无法解析时间 '%s'\n", arg)
	return 2
}

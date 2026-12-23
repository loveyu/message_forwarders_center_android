package main

import (
	"net/http"
	"net/url"
	"os"
	"testing"
)

func TestInvocationProxyResolution(t *testing.T) {
	inv := &Invocation{
		Env: []string{
			"HTTP_PROXY=http://127.0.0.1:7890",
			"http_proxy=http://127.0.0.1:1080",
			"ALL_PROXY=socks5://127.0.0.1:17890",
			"NO_PROXY=127.0.0.1,localhost,.internal.local",
		},
	}

	// 大写 HTTP_PROXY 优先于小写
	if got := inv.ResolveProxyURL("http://example.com/repo.git"); got != "http://127.0.0.1:7890" {
		t.Fatalf("expected HTTP_PROXY, got %q", got)
	}
	// HTTPS 未单独配置时回退 ALL_PROXY
	if got := inv.ResolveProxyURL("https://github.com/a/b.git"); got != "socks5://127.0.0.1:17890" {
		t.Fatalf("expected ALL_PROXY fallback, got %q", got)
	}
	// wss 映射为 https 匹配代理
	if got := inv.ResolveProxyURL("wss://echo.example.com/ws"); got != "socks5://127.0.0.1:17890" {
		t.Fatalf("expected wss proxy, got %q", got)
	}
	// NO_PROXY 命中时直连
	if got := inv.ResolveProxyURL("https://git.internal.local/repo.git"); got != "" {
		t.Fatalf("expected direct for NO_PROXY host, got %q", got)
	}
	if got := inv.ResolveProxyURL("http://127.0.0.1:18384/rest"); got != "" {
		t.Fatalf("expected direct for loopback, got %q", got)
	}

	// NewHTTPTransport HTTP_PROXY + ALL_PROXY 并存时 HTTPS 与 WSS 均应回退 ALL_PROXY
	trMixed := inv.NewHTTPTransport(nil)
	for _, raw := range []string{"https://example.com/", "wss://echo.example.com/ws"} {
		reqURL, _ := url.Parse(raw)
		got, gErr := trMixed.Proxy(&http.Request{URL: reqURL})
		if gErr != nil || got == nil || got.String() != "socks5://127.0.0.1:17890" {
			t.Fatalf("expected ALL_PROXY fallback for %s, got url=%v err=%v", raw, got, gErr)
		}
	}
	if trMixed.IdleConnTimeout <= 0 {
		t.Fatalf("expected positive IdleConnTimeout, got %v", trMixed.IdleConnTimeout)
	}
}

func TestDispatchCommandPanicReturnsNonZero(t *testing.T) {
	const name = "__test_panic_cmd__"
	commandRegistry[name] = registeredCommand{
		Spec: CommandSpec{Name: name, Summary: "test panic"},
		Handler: func(_ *Invocation) int {
			panic("boom")
		},
	}
	defer delete(commandRegistry, name)

	r, w, err := os.Pipe()
	if err != nil {
		t.Fatalf("pipe: %v", err)
	}
	defer r.Close()
	defer w.Close()

	code := dispatchCommand(&Invocation{Cmd: name, Stderr: w})
	if code == 0 {
		t.Fatalf("expected non-zero exit code on panic, got 0")
	}
}

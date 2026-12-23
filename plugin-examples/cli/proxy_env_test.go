package main

import (
	"net/http"
	"net/url"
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

	// NewHTTPTransport HTTP 代理检查
	invHTTP := &Invocation{
		Env: []string{
			"https_proxy=http://127.0.0.1:7890",
		},
	}
	tr := invHTTP.NewHTTPTransport(nil)
	reqURL, _ := url.Parse("https://example.com/")
	gotURL, err := tr.Proxy(&http.Request{URL: reqURL})
	if err != nil || gotURL == nil || gotURL.String() != "http://127.0.0.1:7890" {
		t.Fatalf("unexpected transport proxy: url=%v err=%v", gotURL, err)
	}
}

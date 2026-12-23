package main

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/go-git/go-git/v5/plumbing/transport"
	"golang.org/x/net/http/httpproxy"
	"golang.org/x/net/proxy"
)

func (inv *Invocation) getenvAny(keys ...string) string {
	for _, k := range keys {
		if v := strings.TrimSpace(inv.Getenv(k)); v != "" {
			return v
		}
	}
	return ""
}

// ResolveProxyURL 按当前调用的 inv.Env（不读也不修改进程全局 env）解析目标 URL 应使用的代理地址。
func (inv *Invocation) ResolveProxyURL(rawURL string) string {
	u, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil || u.Host == "" {
		return ""
	}
	httpProxy := inv.getenvAny("HTTP_PROXY", "http_proxy")
	httpsProxy := inv.getenvAny("HTTPS_PROXY", "https_proxy")
	allProxy := inv.getenvAny("ALL_PROXY", "all_proxy")
	noProxy := inv.getenvAny("NO_PROXY", "no_proxy")

	if httpProxy == "" {
		httpProxy = allProxy
	}
	if httpsProxy == "" {
		httpsProxy = allProxy
	}
	if httpProxy == "" && httpsProxy == "" {
		return ""
	}

	// httpproxy 仅按 http/https 方案分流，ws/wss 映射为对应 HTTP 方案做规则匹配。
	matchURL := *u
	switch strings.ToLower(matchURL.Scheme) {
	case "ws":
		matchURL.Scheme = "http"
	case "wss":
		matchURL.Scheme = "https"
	}

	cfg := &httpproxy.Config{
		HTTPProxy:  httpProxy,
		HTTPSProxy: httpsProxy,
		NoProxy:    noProxy,
	}
	proxyURL, pErr := cfg.ProxyFunc()(&matchURL)
	if pErr != nil || proxyURL == nil {
		return ""
	}
	return proxyURL.String()
}

// GitProxyOptions 为 go-git 请求构造基于 inv.Env 的代理选项。
func (inv *Invocation) GitProxyOptions(rawURL string) transport.ProxyOptions {
	return transport.ProxyOptions{
		URL: inv.ResolveProxyURL(rawURL),
	}
}

// NewHTTPTransport 按当前调用的 inv.Env 构造独立 http.Transport（支持 HTTP/HTTPS 与 SOCKS5 代理，并发安全）。
func (inv *Invocation) NewHTTPTransport(tlsCfg *tls.Config) *http.Transport {
	baseDialer := &net.Dialer{
		Timeout:   15 * time.Second,
		KeepAlive: 30 * time.Second,
	}
	tr := &http.Transport{
		DialContext:         baseDialer.DialContext,
		TLSClientConfig:     tlsCfg,
		TLSHandshakeTimeout: 10 * time.Second,
	}

	httpProxy := inv.getenvAny("HTTP_PROXY", "http_proxy")
	httpsProxy := inv.getenvAny("HTTPS_PROXY", "https_proxy")
	allProxy := inv.getenvAny("ALL_PROXY", "all_proxy")
	noProxy := inv.getenvAny("NO_PROXY", "no_proxy")

	if httpProxy == "" && httpsProxy == "" && allProxy != "" {
		if u, err := url.Parse(allProxy); err == nil && (u.Scheme == "socks5" || u.Scheme == "socks5h") {
			if d, dErr := proxy.FromURL(u, baseDialer); dErr == nil {
				if noProxy != "" {
					perHost := proxy.NewPerHost(d, baseDialer)
					perHost.AddFromString(noProxy)
					d = perHost
				}
				if cd, ok := d.(proxy.ContextDialer); ok {
					tr.DialContext = cd.DialContext
				} else {
					tr.DialContext = func(_ context.Context, network, addr string) (net.Conn, error) {
						return d.Dial(network, addr)
					}
				}
				return tr
			}
		}
		httpProxy = allProxy
		httpsProxy = allProxy
	}

	if httpProxy != "" || httpsProxy != "" {
		cfg := &httpproxy.Config{
			HTTPProxy:  httpProxy,
			HTTPSProxy: httpsProxy,
			NoProxy:    noProxy,
		}
		proxyFunc := cfg.ProxyFunc()
		tr.Proxy = func(req *http.Request) (*url.URL, error) {
			return proxyFunc(req.URL)
		}
	}
	return tr
}

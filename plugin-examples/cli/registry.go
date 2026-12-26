package main

import (
	"context"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

const pluginVersion = "flowgate-cli-1.0.0"

// StdinReader 抽象支持 ctx 取消的 stdin 读取器，同时保留底层 fd 供终端属性探测。
type StdinReader interface {
	io.Reader
	Fd() uintptr
}

// Invocation 描述单次命令行调用上下文（独立于主进程全局 stdin/stdout/cwd）。
type Invocation struct {
	Ctx     context.Context
	WinchCh <-chan struct{}
	Cmd     string
	Cwd     string
	Args    []string
	Env     []string
	Stdin   StdinReader
	Stdout  *os.File
	Stderr  *os.File
}

func (inv *Invocation) ResolvePath(p string) string {
	if p == "" {
		return inv.Cwd
	}
	if strings.HasPrefix(p, "~/") {
		if home := inv.Getenv("HOME"); home != "" {
			return filepath.Join(home, p[2:])
		}
	}
	if filepath.IsAbs(p) {
		return filepath.Clean(p)
	}
	return filepath.Clean(filepath.Join(inv.Cwd, p))
}

func (inv *Invocation) Getenv(key string) string {
	prefix := key + "="
	for _, kv := range inv.Env {
		if strings.HasPrefix(kv, prefix) {
			return kv[len(prefix):]
		}
	}
	return ""
}

type CommandSpec struct {
	Name    string `json:"name"`
	Summary string `json:"summary"`
}

type CommandHandler func(inv *Invocation) int

type registeredCommand struct {
	Spec    CommandSpec
	Handler CommandHandler
}

var commandRegistry = map[string]registeredCommand{
	"jq":      {CommandSpec{"jq", "JSON 查询与转换工具 (gojq)"}, runJq},
	"yq":      {CommandSpec{"yq", "YAML/JSON 查询与格式互转工具"}, runYq},
	"ssh":     {CommandSpec{"ssh", "SSH 客户端（支持交互 PTY、远程命令与端口转发）"}, runSsh},
	"scp":     {CommandSpec{"scp", "基于 SFTP 的远程文件上传下载"}, runScp},
	"sftp":    {CommandSpec{"sftp", "交互式/批处理 SFTP 文件客户端"}, runSftp},
	"git":     {CommandSpec{"git", "Git 客户端 (go-git: clone/pull/push/status/log/diff/commit)"}, runGit},
	"sqlite3": {CommandSpec{"sqlite3", "SQLite3 命令行查询与导出工具"}, runSqlite},
	"dig":     {CommandSpec{"dig", "DNS 记录查询工具（支持指定服务器与 +short）"}, runDig},
	"ws":      {CommandSpec{"ws", "WebSocket 命令行交互调试客户端"}, runWs},
	"serve":   {CommandSpec{"serve", "局域网临时 HTTP 静态文件服务"}, runServe},
	"jwt":     {CommandSpec{"jwt", "JWT Header/Payload 解码与过期时间检查"}, runJwt},
	"ts":      {CommandSpec{"ts", "Unix 时间戳与日期时间互转"}, runTs},
}

func init() {
	commandRegistry["fg-cli"] = registeredCommand{
		Spec:    CommandSpec{"fg-cli", "查看 FlowGate CLI 插件版本与全部命令"},
		Handler: runFgCli,
	}
}

func listCommandSpecs() []CommandSpec {
	names := make([]string, 0, len(commandRegistry))
	for k := range commandRegistry {
		names = append(names, k)
	}
	sort.Strings(names)
	res := make([]CommandSpec, 0, len(names))
	for _, n := range names {
		res = append(res, commandRegistry[n].Spec)
	}
	return res
}

func dispatchCommand(inv *Invocation) (exitCode int) {
	entry, ok := commandRegistry[inv.Cmd]
	if !ok {
		_, _ = fmt.Fprintf(inv.Stderr, "fg-cli: 未知命令 '%s'，运行 fg-cli 查看支持列表\n", inv.Cmd)
		return 127
	}
	defer func() {
		if r := recover(); r != nil {
			_, _ = fmt.Fprintf(inv.Stderr, "%s: 内部异常: %v\n", inv.Cmd, r)
			exitCode = 1
		}
	}()
	return entry.Handler(inv)
}

func runFgCli(inv *Invocation) int {
	_, _ = fmt.Fprintf(inv.Stdout, "FlowGate CLI Plugin (%s)\n可用命令:\n", pluginVersion)
	for _, spec := range listCommandSpecs() {
		_, _ = fmt.Fprintf(inv.Stdout, "  %-10s %s\n", spec.Name, spec.Summary)
	}
	return 0
}

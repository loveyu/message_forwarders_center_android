import { Button, Card, Dropdown, Space, Tag, Tooltip, Typography } from "antd"
import {
  ClearOutlined,
  CodeOutlined,
  CopyOutlined,
  PlusOutlined,
  ReloadOutlined,
  ThunderboltOutlined,
  ZoomInOutlined,
  ZoomOutOutlined,
} from "@ant-design/icons"
import type { TerminalEnvData, TerminalSessionInfo } from "@/core/api/terminalTypes"

const QUICK_COMMANDS = [
  { key: "env", label: "查看目录与 FlowGate 变量", cmd: "pwd && env | grep -E '^(FG_|HOME|PATH)'\n" },
  { key: "logs", label: "查看日志目录", cmd: 'ls -lh "$FG_LOGS" 2>/dev/null || ls -lh "$FG_FILES"\n' },
  { key: "ip", label: "查看网络接口", cmd: "ip addr show 2>/dev/null || ifconfig\n" },
  {
    key: "ports",
    label: "查看监听端口",
    cmd: "ss -tulnp 2>/dev/null || netstat -tuln 2>/dev/null || cat /proc/net/tcp\n",
  },
  { key: "df", label: "查看磁盘占用", cmd: "df -h\n" },
  { key: "ps", label: "查看进程与内存", cmd: "free -h 2>/dev/null; ps -ef | head -n 30\n" },
]

interface TerminalHeaderBarProps {
  env?: TerminalEnvData
  activeSession?: TerminalSessionInfo
  hasActiveSession: boolean
  loading: boolean
  creating: boolean
  onRunQuickCommand: (cmd: string) => void
  onFontSizeDelta: (delta: number) => void
  onCopy: () => void
  onClear: () => void
  onOpenDrawer: () => void
  onRefresh: () => void
  onCreateSession: () => void
}

/** Web 控制台终端顶部状态与操作栏。 */
export function TerminalHeaderBar({
  env,
  activeSession,
  hasActiveSession,
  loading,
  creating,
  onRunQuickCommand,
  onFontSizeDelta,
  onCopy,
  onClear,
  onOpenDrawer,
  onRefresh,
  onCreateSession,
}: TerminalHeaderBarProps) {
  return (
    <Card size="small" styles={{ body: { padding: "8px 12px" } }}>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Space wrap size="small">
          <Typography.Text strong>设备终端</Typography.Text>
          {env && (
            <>
              <Tag color={env.ptyAvailable ? "success" : "error"}>
                PTY: {env.ptyAvailable ? "就绪" : "不可用"}
              </Tag>
              <Tag color={env.zshAvailable ? "purple" : "default"}>
                Shell: {env.zshAvailable ? "zsh" : "sh"}
              </Tag>
              <Tooltip
                title={
                  env.cliPlugin.running
                    ? env.cliPlugin.commands.map((c) => c.name).join(", ")
                    : (env.cliPlugin.error ?? "未安装 libcli_plugin.so")
                }
              >
                <Tag color={env.cliPlugin.running ? "cyan" : env.cliPlugin.installed ? "warning" : "default"}>
                  CLI 插件:{" "}
                  {env.cliPlugin.running
                    ? `${env.cliPlugin.commandCount} 命令`
                    : env.cliPlugin.installed
                      ? "未运行"
                      : "未安装"}
                </Tag>
              </Tooltip>
              <Tag
                color={
                  env.termux.installed && env.termux.permissionGranted
                    ? "blue"
                    : env.termux.installed
                      ? "warning"
                      : "default"
                }
              >
                {env.termux.packageName}:{" "}
                {!env.termux.installed
                  ? "未安装"
                  : env.termux.permissionGranted
                    ? `就绪 ${env.termux.versionName ?? ""}`.trim()
                    : "待授权"}
              </Tag>
            </>
          )}
          {activeSession && (
            <Typography.Text type="secondary" className="font-mono text-xs">
              PID {activeSession.pid} · {activeSession.cols}x{activeSession.rows} ·{" "}
              {activeSession.cwd}
            </Typography.Text>
          )}
        </Space>

        <Space wrap size="small">
          <Dropdown
            menu={{
              items: QUICK_COMMANDS.map((c) => ({ key: c.key, label: c.label })),
              onClick: ({ key }) => {
                const found = QUICK_COMMANDS.find((c) => c.key === key)
                if (found) onRunQuickCommand(found.cmd)
              },
            }}
            disabled={!activeSession?.alive}
          >
            <Button size="small" icon={<ThunderboltOutlined />}>
              快捷命令
            </Button>
          </Dropdown>
          <Tooltip title="缩小字体">
            <Button size="small" icon={<ZoomOutOutlined />} onClick={() => onFontSizeDelta(-1)} />
          </Tooltip>
          <Tooltip title="放大字体">
            <Button size="small" icon={<ZoomInOutlined />} onClick={() => onFontSizeDelta(1)} />
          </Tooltip>
          <Tooltip title="复制选区（无选区则复制当前屏）">
            <Button
              size="small"
              icon={<CopyOutlined />}
              disabled={!hasActiveSession}
              onClick={onCopy}
            >
              复制
            </Button>
          </Tooltip>
          <Tooltip title="清屏">
            <Button
              size="small"
              icon={<ClearOutlined />}
              disabled={!hasActiveSession}
              onClick={onClear}
            />
          </Tooltip>
          <Button size="small" icon={<CodeOutlined />} onClick={onOpenDrawer}>
            Termux / 单次执行
          </Button>
          <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={onRefresh}>
            刷新
          </Button>
          <Button
            size="small"
            type="primary"
            icon={<PlusOutlined />}
            loading={creating}
            disabled={env ? !env.ptyAvailable : false}
            onClick={onCreateSession}
          >
            新建会话
          </Button>
        </Space>
      </div>
    </Card>
  )
}

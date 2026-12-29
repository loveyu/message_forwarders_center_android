import { useEffect, useRef, useState } from "react"
import {
  Alert,
  App as AntdApp,
  Button,
  Divider,
  Drawer,
  Form,
  Input,
  InputNumber,
  Radio,
  Space,
  Switch,
  Tag,
  Typography,
} from "antd"
import { PlayCircleOutlined, SaveOutlined } from "@ant-design/icons"
import { debugApi } from "@/core/api/endpoints"
import type {
  ShellRuntimeType,
  TerminalEnvData,
  TerminalExecResultData,
} from "@/core/api/terminalTypes"

interface TermuxExecDrawerProps {
  open: boolean
  env?: TerminalEnvData
  onClose: () => void
  onEnvUpdated: (next: TerminalEnvData) => void
}

interface TermuxConfigFormValues {
  defaultRuntime: ShellRuntimeType
  packageName: string
  serviceClass: string
  runCommandAction: string
  permission: string
  workDir: string
}

/**
 * 终端右侧抽屉：
 * 1. 单次命令执行（支持 local / 外部 Termux 专用包并展示 stdout/stderr/exitCode）；
 * 2. 外部 Termux / 专用包插件参数配置（包名、Service、Action、权限与默认目录）。
 */
export function TermuxExecDrawer({ open, env, onClose, onEnvUpdated }: TermuxExecDrawerProps) {
  const { message } = AntdApp.useApp()
  const [runtime, setRuntime] = useState<ShellRuntimeType>("termux")
  const [command, setCommand] = useState("uname -a && id")
  const [stdinText, setStdinText] = useState("")
  const [timeoutSec, setTimeoutSec] = useState<number>(15)
  const [background, setBackground] = useState(true)
  const [running, setRunning] = useState(false)
  const [execResult, setExecResult] = useState<TerminalExecResultData | null>(null)
  const [cliSource, setCliSource] = useState("")
  const [installingCli, setInstallingCli] = useState(false)
  const [saving, setSaving] = useState(false)
  const [form] = Form.useForm<TermuxConfigFormValues>()
  const initializedForOpenRef = useRef(false)

  // 每次打开抽屉并在 env 就绪后初始化一次表单，避免编辑期间被后台 env 刷新静默覆写草稿
  useEffect(() => {
    if (!open) {
      initializedForOpenRef.current = false
      return
    }
    if (!env || initializedForOpenRef.current) return
    initializedForOpenRef.current = true
    form.setFieldsValue({
      defaultRuntime: env.termux.defaultRuntime,
      packageName: env.termux.packageName,
      serviceClass: env.termux.serviceClass,
      runCommandAction: env.termux.runCommandAction,
      permission: env.termux.permission,
      workDir: env.termux.workDir,
    })
  }, [open, env, form])

  const handleExec = async () => {
    const trimmed = command.trim()
    if (!trimmed) {
      message.warning("请输入要执行的命令")
      return
    }
    setRunning(true)
    try {
      const res = await debugApi.execTerminalCommand({
        command: trimmed,
        runtime,
        stdin: stdinText.length > 0 ? stdinText : undefined,
        timeoutMs: Math.max(1, timeoutSec) * 1000,
        background,
      })
      setExecResult(res)
    } catch (err) {
      message.error(err instanceof Error ? err.message : "执行失败")
    } finally {
      setRunning(false)
    }
  }

  const handleInstallCliPlugin = async () => {
    const src = cliSource.trim()
    if (!src) {
      message.warning("请输入 libcli_plugin.so 的 HTTPS 下载链接或设备本地路径")
      return
    }
    setInstallingCli(true)
    try {
      const next = await debugApi.installCliPlugin({ source: src })
      onEnvUpdated(next)
      message.success(
        next.cliPlugin.running
          ? `CLI 插件就绪，已加载 ${next.cliPlugin.commandCount} 条命令`
          : "CLI 插件已安装（若已加载旧版请重启应用生效）",
      )
    } catch (err) {
      message.error(err instanceof Error ? err.message : "安装 CLI 插件失败")
    } finally {
      setInstallingCli(false)
    }
  }

  const handleSaveConfig = async () => {
    setSaving(true)
    try {
      const values = await form.validateFields()
      const next = await debugApi.updateTerminalConfig(values)
      onEnvUpdated(next)
      message.success("已保存 Termux / 专用包配置")
    } catch (err) {
      if (err && typeof err === "object" && "errorFields" in err) {
        return
      }
      message.error(err instanceof Error ? err.message : "保存配置失败")
    } finally {
      setSaving(false)
    }
  }

  const busy = saving || installingCli || running

  return (
    <Drawer
      title="单次命令执行与 Termux 插件配置"
      open={open}
      onClose={() => {
        if (!busy) onClose()
      }}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: !busy }}
      size={520}
      destroyOnHidden={false}
    >
      <Space orientation="vertical" size="middle" className="w-full">
        <div>
          <Typography.Title level={5} className="!mt-0">
            单次命令执行（复用规则引擎执行器）
          </Typography.Title>
          <Space orientation="vertical" size="small" className="w-full">
            <Radio.Group
              value={runtime}
              onChange={(e) => setRuntime(e.target.value as ShellRuntimeType)}
              optionType="button"
              buttonStyle="solid"
              options={[
                { label: "本地 Shell (local)", value: "local" },
                {
                  label: `外部插件 (${env?.termux.packageName ?? "com.termux"})`,
                  value: "termux",
                },
              ]}
            />
            {runtime === "termux" && env?.termux.diagnostic && (
              <Alert type="warning" showIcon title={env.termux.diagnostic} />
            )}
            <Input.TextArea
              value={command}
              onChange={(e) => setCommand(e.target.value)}
              rows={3}
              placeholder="输入 shell 命令或脚本路径，例如：python3 -V"
              className="font-mono"
            />
            <Input.TextArea
              value={stdinText}
              onChange={(e) => setStdinText(e.target.value)}
              rows={2}
              placeholder="可选 stdin 数据（模拟规则引擎向命令管道输入消息）"
              className="font-mono"
            />
            <div className="flex flex-wrap items-center justify-between gap-2">
              <Space>
                <span className="text-xs text-black/60 dark:text-white/60">超时(秒)</span>
                <InputNumber
                  min={1}
                  max={120}
                  value={timeoutSec}
                  onChange={(v) => setTimeoutSec(v ?? 15)}
                  size="small"
                />
                {runtime === "termux" && (
                  <Space size={4}>
                    <span className="text-xs text-black/60 dark:text-white/60">后台执行</span>
                    <Switch size="small" checked={background} onChange={setBackground} />
                  </Space>
                )}
              </Space>
              <Button
                type="primary"
                icon={<PlayCircleOutlined />}
                loading={running}
                onClick={handleExec}
              >
                执行
              </Button>
            </div>
          </Space>
        </div>

        {execResult && (
          <div className="rounded-md border border-black/10 bg-black/[0.02] p-3 dark:border-white/10 dark:bg-white/[0.03]">
            <Space wrap className="mb-2">
              <Tag color={execResult.ok ? "success" : "error"}>
                exitCode: {execResult.exitCode}
              </Tag>
              <Tag>{execResult.runtime}</Tag>
              <Tag>{execResult.durationMs} ms</Tag>
              {execResult.timedOut && <Tag color="warning">超时</Tag>}
              {execResult.truncated && <Tag color="warning">已截断</Tag>}
            </Space>
            {execResult.error && (
              <Alert type="error" showIcon title={execResult.error} className="mb-2" />
            )}
            {execResult.stdout && (
              <div className="mb-2">
                <div className="mb-1 text-xs font-medium text-black/60 dark:text-white/60">
                  stdout
                </div>
                <pre className="m-0 max-h-52 overflow-auto rounded bg-[#0d1117] p-2 text-xs text-[#e6edf3]">
                  {execResult.stdout}
                </pre>
              </div>
            )}
            {execResult.stderr && (
              <div>
                <div className="mb-1 text-xs font-medium text-red-500">stderr</div>
                <pre className="m-0 max-h-40 overflow-auto rounded bg-[#0d1117] p-2 text-xs text-red-300">
                  {execResult.stderr}
                </pre>
              </div>
            )}
          </div>
        )}

        <Divider className="!my-2" />

        <div>
          <Typography.Title level={5} className="!mt-0">
            CLI 工具集插件（libcli_plugin.so）
          </Typography.Title>
          <Space orientation="vertical" size="small" className="w-full">
            <Space wrap size={4}>
              <Tag color={env?.cliPlugin.running ? "cyan" : "default"}>
                {env?.cliPlugin.running
                  ? `运行中 · ${env.cliPlugin.version ?? ""}`
                  : env?.cliPlugin.installed
                    ? "已安装（未运行）"
                    : "未安装"}
              </Tag>
              {env?.cliPlugin.commands.map((c) => (
                <Tag key={c.name} className="!m-0 font-mono text-xs">
                  {c.name}
                </Tag>
              ))}
            </Space>
            {env?.cliPlugin.error && (
              <Alert type="error" showIcon title={env.cliPlugin.error} />
            )}
            <Space.Compact className="w-full">
              <Input
                size="small"
                value={cliSource}
                onChange={(e) => setCliSource(e.target.value)}
                placeholder="输入 https://.../libcli_plugin.so 或 /sdcard/... 路径"
              />
              <Button
                size="small"
                type="primary"
                loading={installingCli}
                onClick={handleInstallCliPlugin}
              >
                安装
              </Button>
            </Space.Compact>
          </Space>
        </div>

        <Divider className="!my-2" />

        <div>
          <Typography.Title level={5} className="!mt-0">
            Termux / 专用包对接配置
          </Typography.Title>
          <Form form={form} layout="vertical" size="small">
            <Form.Item label="默认执行 Runtime" name="defaultRuntime">
              <Radio.Group
                options={[
                  { label: "local", value: "local" },
                  { label: "termux", value: "termux" },
                ]}
              />
            </Form.Item>
            <Form.Item label="目标包名（默认 com.termux，可填专用包名）" name="packageName">
              <Input placeholder="com.termux" />
            </Form.Item>
            <Form.Item
              label="Service 类名（留空默认 <packageName>.app.RunCommandService）"
              name="serviceClass"
            >
              <Input placeholder={env?.termux.resolvedServiceClass ?? ""} />
            </Form.Item>
            <Form.Item label="RUN_COMMAND Action" name="runCommandAction">
              <Input placeholder="com.termux.RUN_COMMAND" />
            </Form.Item>
            <Form.Item label="权限名" name="permission">
              <Input placeholder="com.termux.permission.RUN_COMMAND" />
            </Form.Item>
            <Form.Item label="默认工作目录（留空自动推导）" name="workDir">
              <Input placeholder={env?.termux.resolvedWorkDir ?? ""} />
            </Form.Item>
            <Button
              type="primary"
              icon={<SaveOutlined />}
              loading={saving}
              onClick={handleSaveConfig}
            >
              保存配置
            </Button>
          </Form>
        </div>
      </Space>
    </Drawer>
  )
}

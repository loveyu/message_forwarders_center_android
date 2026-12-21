import { useEffect, useState } from "react"
import {
  Alert,
  App as AntdApp,
  Button,
  Input,
  InputNumber,
  Select,
  Space,
  Switch,
  Tag,
  Typography,
} from "antd"
import { PlayCircleOutlined, SaveOutlined } from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { CodeEditor } from "@/components/CodeEditor"
import { ResizableDrawer } from "@/components/ResizableDrawer"
import { debugApi } from "@/core/api/endpoints"
import type { ScriptDetailData, ScriptRunData } from "@/core/api/types"

const WIFI_EVENT_OPTIONS = [
  { label: "wifi_captive_portal (检测到 Portal)", value: "wifi_captive_portal" },
  { label: "wifi_available (WiFi 连入)", value: "wifi_available" },
  { label: "wifi_validated (通过外网验证)", value: "wifi_validated" },
  { label: "wifi_bssid_changed (AP 漫游切换)", value: "wifi_bssid_changed" },
  { label: "wifi_lost (WiFi 断开)", value: "wifi_lost" },
]

const DEFAULT_TEMPLATE = `// 可用全局对象：event, config, net, http, storage, ui, log
const wifi = event || net.getCurrentWifi();
log.info("当前 WiFi:", JSON.stringify(wifi));
JSON.stringify({ ok: true, wifi });
`

interface ScriptEditorDrawerProps {
  open: boolean
  mode: "create" | "edit"
  loadingDetail: boolean
  detail: ScriptDetailData | null
  detailError: string | null
  onClose: () => void
  onSaved: () => void
}

/** 动态脚本编辑、保存与实时试跑抽屉。 */
export function ScriptEditorDrawer({
  open,
  mode,
  loadingDetail,
  detail,
  detailError,
  onClose,
  onSaved,
}: ScriptEditorDrawerProps) {
  const { message } = AntdApp.useApp()

  const [name, setName] = useState("")
  const [content, setContent] = useState(DEFAULT_TEMPLATE)
  const [enabled, setEnabled] = useState(true)
  const [events, setEvents] = useState<string[]>(["wifi_captive_portal"])
  const [ssid, setSsid] = useState("")
  const [captivePortalOnly, setCaptivePortalOnly] = useState(true)
  const [timeoutMs, setTimeoutMs] = useState(15_000)
  const [runResult, setRunResult] = useState<ScriptRunData | null>(null)
  const [runError, setRunError] = useState<string | null>(null)

  useEffect(() => {
    if (!open) return
    setRunResult(null)
    setRunError(null)
    if (mode === "create") {
      setName("")
      setContent(DEFAULT_TEMPLATE)
      setEnabled(true)
      setEvents(["wifi_captive_portal"])
      setSsid("")
      setCaptivePortalOnly(true)
      setTimeoutMs(15_000)
    } else if (detail) {
      setName(detail.name)
      setContent(detail.content)
      setEnabled(detail.rule.enabled)
      setEvents(detail.rule.events)
      setSsid(detail.rule.ssid ?? "")
      setCaptivePortalOnly(detail.rule.captivePortalOnly)
      setTimeoutMs(detail.timeoutMs || 15_000)
    }
  }, [open, mode, detail])

  const saveMutation = useMutation({
    mutationFn: () =>
      debugApi.saveScript({
        name: name.trim(),
        content,
        rule: {
          enabled,
          events,
          ssid: ssid.trim() || undefined,
          captivePortalOnly,
        },
      }),
    onSuccess: (res) => {
      message.success(`脚本「${res.name}」已保存到手机`)
      onSaved()
    },
    onError: (err) => {
      message.error(err instanceof Error ? err.message : "保存脚本失败")
    },
  })

  const runMutation = useMutation({
    mutationFn: () =>
      debugApi.runScript({
        name: name.trim() || "inline",
        script: content,
        config: detail?.config ?? undefined,
        timeoutMs,
      }),
    onSuccess: (res) => {
      setRunError(null)
      setRunResult(res)
      if (res.scriptOk) {
        message.success(`试跑完成 (${res.durationMs}ms)`)
      } else {
        message.warning(res.error ?? "脚本执行失败")
      }
    },
    onError: (err) => {
      setRunResult(null)
      setRunError(err instanceof Error ? err.message : "脚本执行失败")
    },
  })

  const canSubmit = Boolean(name.trim() && content.trim())

  return (
    <ResizableDrawer
      storageKey="script-editor-drawer"
      open={open}
      onClose={onClose}
      defaultWidth={760}
      title={
        <Space size={8}>
          <span>{mode === "create" ? "新建动态脚本" : `编辑脚本：${name || "..."}`}</span>
          {detail?.source === "config" && <Tag color="blue">主配置托管（保存将生成本地覆盖）</Tag>}
          {detail?.source === "override" && <Tag color="gold">本地覆盖中</Tag>}
        </Space>
      }
      extra={
        <Space size={8}>
          <Button
            size="small"
            icon={<PlayCircleOutlined />}
            loading={runMutation.isPending}
            disabled={!content.trim()}
            onClick={() => runMutation.mutate()}
          >
            试跑当前代码
          </Button>
          <Button
            size="small"
            type="primary"
            icon={<SaveOutlined />}
            loading={saveMutation.isPending}
            disabled={!canSubmit}
            onClick={() => saveMutation.mutate()}
          >
            保存到手机
          </Button>
        </Space>
      }
    >
      <div className="space-y-3">
        {detailError && (
          <Alert
            type="warning"
            showIcon
            message="读取已有脚本源码失败（旧版手机端暂不支持按名称读取源码，可直接贴入代码覆盖保存或试跑）"
            description={detailError}
          />
        )}

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <div>
            <Typography.Text type="secondary" className="mb-1 block text-xs">
              脚本名称（字母/数字/下划线/短横线）
            </Typography.Text>
            <Input
              size="small"
              disabled={mode === "edit"}
              placeholder="例如 wsw_portal_auth"
              value={name}
              onChange={(e) => setName(e.target.value)}
            />
          </div>
          <div>
            <Typography.Text type="secondary" className="mb-1 block text-xs">
              限定 SSID（留空不限，Portal 场景建议留空并在脚本内按 IP 判断）
            </Typography.Text>
            <Input
              size="small"
              placeholder="留空不限"
              value={ssid}
              onChange={(e) => setSsid(e.target.value)}
            />
          </div>
        </div>

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
          <div className="sm:col-span-2">
            <Typography.Text type="secondary" className="mb-1 block text-xs">
              触发事件（留空匹配全部 WiFi 事件）
            </Typography.Text>
            <Select
              size="small"
              mode="multiple"
              allowClear
              className="w-full"
              options={WIFI_EVENT_OPTIONS}
              value={events}
              onChange={setEvents}
              placeholder="选择触发事件"
            />
          </div>
          <div>
            <Typography.Text type="secondary" className="mb-1 block text-xs">
              试跑超时 (ms)
            </Typography.Text>
            <InputNumber
              size="small"
              min={500}
              max={60_000}
              step={1000}
              value={timeoutMs}
              onChange={(v) => setTimeoutMs(Number(v) || 15_000)}
              className="!w-full"
            />
          </div>
        </div>

        <Space size={20} wrap>
          <Space size={6}>
            <Switch size="small" checked={enabled} onChange={setEnabled} />
            <Typography.Text className="text-xs">启用自动触发</Typography.Text>
          </Space>
          <Space size={6}>
            <Switch size="small" checked={captivePortalOnly} onChange={setCaptivePortalOnly} />
            <Typography.Text className="text-xs">仅在 Captive Portal 时触发</Typography.Text>
          </Space>
          {detail?.config && (
            <Tag color="geekblue" className="!m-0">
              已绑定主配置 config（{Object.keys(detail.config).length} 项）
            </Tag>
          )}
        </Space>

        <CodeEditor
          value={loadingDetail ? "// 正在加载脚本内容..." : content}
          onChange={setContent}
          language="javascript"
          height="360px"
          showToolbar
          title="QuickJS 源码"
          defaultWrap={false}
        />

        {runError && <Alert type="error" showIcon message="试跑失败" description={runError} />}

        {runResult && (
          <div className="space-y-2 rounded border border-black/10 p-3 text-xs dark:border-white/10">
            <div className="flex flex-wrap items-center gap-2">
              <Tag color={runResult.scriptOk ? "success" : "error"} className="!m-0">
                {runResult.scriptOk ? "执行成功" : "执行失败"}
              </Tag>
              <span className="opacity-65">耗时 {runResult.durationMs} ms</span>
              {runResult.error && (
                <Typography.Text type="danger">{runResult.error}</Typography.Text>
              )}
            </div>
            {runResult.output != null && (
              <div>
                <div className="mb-1 font-medium opacity-70">返回值：</div>
                <pre className="mono m-0 max-h-40 overflow-auto rounded bg-black/[0.03] p-2 dark:bg-white/[0.04]">
                  {runResult.output}
                </pre>
              </div>
            )}
            {runResult.logs.length > 0 && (
              <div>
                <div className="mb-1 font-medium opacity-70">
                  本次日志 ({runResult.logs.length})：
                </div>
                <pre className="mono m-0 max-h-40 overflow-auto rounded bg-black/[0.03] p-2 dark:bg-white/[0.04]">
                  {runResult.logs.join("\n")}
                </pre>
              </div>
            )}
          </div>
        )}
      </div>
    </ResizableDrawer>
  )
}

import { useEffect, useMemo, useRef, useState } from "react"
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
  Tooltip,
  Typography,
} from "antd"
import {
  CheckCircleOutlined,
  CloseCircleOutlined,
  CloudDownloadOutlined,
  PlayCircleOutlined,
  SafetyCertificateOutlined,
  SaveOutlined,
} from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { CodeEditor } from "@/components/CodeEditor"
import { extractScriptRunFromError, validateQuickJsLocally } from "@/components/quickjsLanguage"
import { ResizableDrawer } from "@/components/ResizableDrawer"
import { debugApi } from "@/core/api/endpoints"
import type { ScriptDetailData, ScriptRunData, ScriptValidateData } from "@/core/api/types"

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
  detailLoaded: boolean
  detail: ScriptDetailData | null
  detailError: string | null
  availableNetworkGroups: string[]
  refreshingRemote?: boolean
  onRefreshRemote?: (name: string) => void
  onClose: () => void
  onSaved: (name: string) => void
}

/** 动态脚本编辑、本地/远程语法校验、保存与实时试跑抽屉（编辑区占满剩余高度）。 */
export function ScriptEditorDrawer({
  open,
  mode,
  loadingDetail,
  detailLoaded,
  detail,
  detailError,
  availableNetworkGroups,
  refreshingRemote,
  onRefreshRemote,
  onClose,
  onSaved,
}: ScriptEditorDrawerProps) {
  const { message } = AntdApp.useApp()

  const [name, setName] = useState("")
  const [content, setContent] = useState(DEFAULT_TEMPLATE)
  const [enabled, setEnabled] = useState(true)
  const [events, setEvents] = useState<string[]>(["wifi_captive_portal"])
  const [wifiGroups, setWifiGroups] = useState<string[]>([])
  const [ssids, setSsids] = useState<string[]>([])
  const [captivePortalOnly, setCaptivePortalOnly] = useState(true)
  const [timeoutMs, setTimeoutMs] = useState(15_000)
  const [runResult, setRunResult] = useState<ScriptRunData | null>(null)
  const [runError, setRunError] = useState<string | null>(null)
  const [remoteCheck, setRemoteCheck] = useState<ScriptValidateData | null>(null)
  const hydratedKeyRef = useRef<string | null>(null)
  const targetKeyRef = useRef<string | null>(null)
  const dirtyRef = useRef(false)
  const openEpochRef = useRef(0)

  useEffect(() => {
    if (!open) {
      openEpochRef.current += 1
      hydratedKeyRef.current = null
      targetKeyRef.current = null
      dirtyRef.current = false
      return
    }
    const targetKey = mode === "create" ? "create" : detail ? `edit:${detail.name}` : null
    if (targetKey !== targetKeyRef.current) {
      openEpochRef.current += 1
      targetKeyRef.current = targetKey
      dirtyRef.current = false
    }
    const nextKey =
      mode === "create"
        ? "create"
        : detail
          ? `edit:${detail.name}:${detailLoaded ? "loaded" : "stub"}:${detail.remoteUpdatedMs ?? 0}`
          : null
    if (!nextKey || hydratedKeyRef.current === nextKey) return
    // 用户已有未保存草稿时，禁止后台 remoteUpdatedMs 或详情轮询静默覆盖编辑内容
    if (dirtyRef.current) {
      hydratedKeyRef.current = nextKey
      return
    }
    hydratedKeyRef.current = nextKey

    setRunResult(null)
    setRunError(null)
    setRemoteCheck(null)
    if (mode === "create") {
      setName("")
      setContent(DEFAULT_TEMPLATE)
      setEnabled(true)
      setEvents(["wifi_captive_portal"])
      setWifiGroups([])
      setSsids([])
      setCaptivePortalOnly(true)
      setTimeoutMs(15_000)
    } else if (detail) {
      setName(detail.name)
      setContent(detail.content)
      setEnabled(detail.rule.enabled)
      setEvents(detail.rule.events)
      setWifiGroups(detail.rule.wifiGroups ?? [])
      setSsids(
        detail.rule.ssids ??
          (detail.rule.ssid ? detail.rule.ssid.split(",").map((s) => s.trim()).filter(Boolean) : []),
      )
      setCaptivePortalOnly(detail.rule.captivePortalOnly)
      setTimeoutMs(detail.rule.timeoutMs ?? (detail.timeoutMs || 15_000))
    }
  }, [open, mode, detail, detailLoaded])

  const localCheck = useMemo(() => {
    if (loadingDetail) return { valid: true }
    return validateQuickJsLocally(content)
  }, [content, loadingDetail])

  const handleContentChange = (next: string) => {
    if (loadingDetail) return
    dirtyRef.current = true
    setContent(next)
    setRemoteCheck(null)
  }

  const validateMutation = useMutation({
    mutationFn: async (epoch: number) => {
      try {
        const res = await debugApi.validateScript({ script: content })
        return { epoch, res }
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err)
        // 兼容旧版手机端：不支持 /scripts/validate 时回退到远程无副作用编译检查
        if (msg.includes("404") || msg.toLowerCase().includes("not found")) {
          try {
            const run = await debugApi.runScript({
              name: "syntax_check",
              script: `new Function(${JSON.stringify(content)}); "ok";`,
              timeoutMs: 3_000,
            })
            return { epoch, res: { valid: run.scriptOk, error: run.error, durationMs: run.durationMs } }
          } catch (runErr) {
            const extracted = extractScriptRunFromError(runErr)
            if (extracted) {
              return {
                epoch,
                res: {
                  valid: false,
                  error: extracted.error,
                  durationMs: extracted.durationMs,
                },
              }
            }
            throw runErr
          }
        }
        throw err
      }
    },
    onSuccess: ({ epoch, res }) => {
      if (epoch !== openEpochRef.current) return
      setRemoteCheck(res)
      if (res.valid) {
        message.success(`远程 QuickJS 语法校验通过 (${res.durationMs}ms)`)
      } else {
        message.error(`远程 QuickJS 语法错误：${res.error ?? "未知错误"}`)
      }
    },
    onError: (err, epoch) => {
      if (epoch !== openEpochRef.current) return
      const errMsg = err instanceof Error ? err.message : "远程校验失败"
      setRemoteCheck({ valid: false, error: errMsg, durationMs: 0 })
      message.error(errMsg)
    },
  })

  const saveMutation = useMutation({
    mutationFn: () => {
      const normalizedGroups = Array.from(
        new Set(wifiGroups.map((g) => g.trim()).filter(Boolean)),
      )
      const normalizedSsids = Array.from(new Set(ssids.map((s) => s.trim()).filter(Boolean)))
      return debugApi.saveScript({
        name: name.trim(),
        content,
        rule: {
          enabled,
          events,
          wifiGroups: normalizedGroups,
          ssids: normalizedSsids,
          ssid: normalizedSsids.length > 0 ? normalizedSsids.join(",") : undefined,
          captivePortalOnly,
          timeoutMs,
        },
      })
    },
    onSuccess: (res) => {
      dirtyRef.current = false
      message.success(`脚本「${res.name}」已保存到手机`)
      onSaved(res.name)
    },
    onError: (err) => {
      message.error(err instanceof Error ? err.message : "保存脚本失败")
    },
  })

  const runMutation = useMutation({
    mutationFn: async (epoch: number) => {
      const res = await debugApi.runScript({
        name: name.trim() || "inline",
        script: content,
        config: detail?.config ?? undefined,
        timeoutMs,
      })
      return { epoch, res }
    },
    onSuccess: ({ epoch, res }) => {
      if (epoch !== openEpochRef.current) return
      setRunError(null)
      setRunResult(res)
      if (res.scriptOk) {
        message.success(`试跑完成 (${res.durationMs}ms)`)
      } else {
        message.warning(res.error ?? "脚本执行失败")
      }
    },
    onError: (err, epoch) => {
      if (epoch !== openEpochRef.current) return
      const extracted = extractScriptRunFromError(err)
      if (extracted) {
        setRunError(null)
        setRunResult(extracted)
        message.warning(extracted.error ?? "脚本执行失败")
      } else {
        setRunResult(null)
        setRunError(err instanceof Error ? err.message : "脚本执行失败")
      }
    },
  })

  const handleSave = () => {
    if (!localCheck.valid) {
      message.error(`请先修复语法错误再保存：${localCheck.error}`)
      return
    }
    saveMutation.mutate()
  }

  const handleValidate = () => {
    if (!localCheck.valid) {
      message.warning(`本地语法检查未通过：${localCheck.error}`)
    }
    validateMutation.mutate(openEpochRef.current)
  }

  const canSubmit = Boolean(
    name.trim() && content.trim() && !loadingDetail && !(mode === "edit" && detailError && !detailLoaded),
  )

  const syntaxBadge = (
    <Space size={4} className="ml-1">
      {localCheck.valid ? (
        <Tag color="success" icon={<CheckCircleOutlined />} className="!m-0 !text-[10px] !leading-4">
          本地语法正常
        </Tag>
      ) : (
        <Tooltip title={localCheck.error}>
          <Tag color="error" icon={<CloseCircleOutlined />} className="!m-0 !text-[10px] !leading-4">
            本地语法错误
          </Tag>
        </Tooltip>
      )}
      {remoteCheck && (
        <Tooltip title={remoteCheck.error ?? `QuickJS 耗时 ${remoteCheck.durationMs}ms`}>
          <Tag
            color={remoteCheck.valid ? "processing" : "error"}
            className="!m-0 !text-[10px] !leading-4"
          >
            {remoteCheck.valid ? `QuickJS 通过 (${remoteCheck.durationMs}ms)` : "QuickJS 报错"}
          </Tag>
        </Tooltip>
      )}
    </Space>
  )

  return (
    <ResizableDrawer
      storageKey="script-editor-drawer"
      open={open}
      onClose={() => {
        if (!saveMutation.isPending) onClose()
      }}
      closable={!saveMutation.isPending}
      keyboard={!saveMutation.isPending}
      mask={{ closable: !saveMutation.isPending }}
      defaultWidth={820}
      styles={{
        body: {
          display: "flex",
          flexDirection: "column",
          flex: 1,
          minHeight: 0,
          overflow: "hidden",
          padding: "12px 16px",
        },
      }}
      title={
        <Space size={8}>
          <span>{mode === "create" ? "新建动态脚本" : `编辑脚本：${name || "..."}`}</span>
          {detail?.source === "config" && <Tag color="blue">主配置托管（保存将生成本地覆盖）</Tag>}
          {detail?.source === "override" && <Tag color="gold">本地覆盖中</Tag>}
        </Space>
      }
      extra={
        <Space size={6}>
          <Button
            size="small"
            icon={<SafetyCertificateOutlined />}
            loading={validateMutation.isPending}
            disabled={!content.trim() || loadingDetail}
            onClick={handleValidate}
          >
            校验语法
          </Button>
          <Button
            size="small"
            icon={<PlayCircleOutlined />}
            loading={runMutation.isPending}
            disabled={!content.trim() || loadingDetail}
            onClick={() => runMutation.mutate(openEpochRef.current)}
          >
            试跑
          </Button>
          <Button
            size="small"
            type="primary"
            icon={<SaveOutlined />}
            loading={saveMutation.isPending}
            disabled={!canSubmit}
            onClick={handleSave}
          >
            保存
          </Button>
        </Space>
      }
    >
      <div className="flex min-h-0 flex-1 flex-col gap-2.5 overflow-hidden">
        {detailError && (
          <Alert
            className="shrink-0"
            type="warning"
            showIcon
            message="读取已有脚本源码失败"
            description={detailError}
          />
        )}

        <div className="grid shrink-0 grid-cols-1 gap-2 sm:grid-cols-12">
          <div className="sm:col-span-4">
            <Typography.Text type="secondary" className="mb-0.5 block text-[11px]">
              脚本名称
            </Typography.Text>
            <Input
              size="small"
              disabled={mode === "edit" || loadingDetail}
              placeholder="wsw_portal_auth"
              value={name}
              onChange={(e) => {
                dirtyRef.current = true
                setName(e.target.value)
              }}
            />
          </div>
          <div className="sm:col-span-6">
            <Typography.Text type="secondary" className="mb-0.5 block text-[11px]">
              触发事件
            </Typography.Text>
            <Select
              size="small"
              mode="multiple"
              maxTagCount="responsive"
              allowClear
              disabled={loadingDetail}
              className="w-full"
              options={WIFI_EVENT_OPTIONS}
              value={events}
              onChange={(v) => {
                dirtyRef.current = true
                setEvents(v)
              }}
              placeholder="全部 WiFi 事件"
            />
          </div>
          <div className="sm:col-span-2">
            <Typography.Text type="secondary" className="mb-0.5 block text-[11px]">
              超时 (ms)
            </Typography.Text>
            <InputNumber
              size="small"
              min={500}
              max={60_000}
              step={1000}
              disabled={loadingDetail}
              value={timeoutMs}
              onChange={(v) => {
                dirtyRef.current = true
                setTimeoutMs(Number(v) || 15_000)
              }}
              className="!w-full"
            />
          </div>
          <div className="sm:col-span-5">
            <Typography.Text type="secondary" className="mb-0.5 block text-[11px]">
              限定 WiFi 分组（复用 networkGroups）
            </Typography.Text>
            <Select
              size="small"
              mode="tags"
              maxTagCount="responsive"
              allowClear
              disabled={loadingDetail}
              tokenSeparators={[","]}
              className="w-full"
              options={availableNetworkGroups.map((g) => ({ label: g, value: g }))}
              value={wifiGroups}
              onChange={(v) => {
                dirtyRef.current = true
                setWifiGroups(v)
              }}
              placeholder="如 office（留空不限）"
            />
          </div>
          <div className="sm:col-span-7">
            <Typography.Text type="secondary" className="mb-0.5 block text-[11px]">
              限定 SSID / 正则（多值，支持 ~正则）
            </Typography.Text>
            <Select
              size="small"
              mode="tags"
              maxTagCount="responsive"
              allowClear
              disabled={loadingDetail}
              tokenSeparators={[","]}
              className="w-full"
              value={ssids}
              onChange={(v) => {
                dirtyRef.current = true
                setSsids(v)
              }}
              placeholder="留空不限；例：wsw-download, ~OP-.*"
            />
          </div>
        </div>

        <Space size={16} wrap className="shrink-0">
          <Space size={6}>
            <Switch
              size="small"
              disabled={loadingDetail}
              checked={enabled}
              onChange={(v) => {
                dirtyRef.current = true
                setEnabled(v)
              }}
            />
            <Typography.Text className="text-xs">启用自动触发</Typography.Text>
          </Space>
          <Space size={6}>
            <Switch
              size="small"
              disabled={loadingDetail}
              checked={captivePortalOnly}
              onChange={(v) => {
                dirtyRef.current = true
                setCaptivePortalOnly(v)
              }}
            />
            <Typography.Text className="text-xs">仅 Captive Portal 触发</Typography.Text>
          </Space>
          {detail?.config && (
            <Tag color="geekblue" className="!m-0">
              主配置 config（{Object.keys(detail.config).length} 项）
            </Tag>
          )}
          {detail?.contentUrl && (
            <Space size={6} wrap>
              <Tooltip title={detail.contentUrl}>
                <Tag color={detail.remoteError ? "error" : detail.remoteCached ? "cyan" : "warning"} className="!m-0">
                  远端 URL{detail.remoteCached ? "（已缓存）" : "（未缓存）"}
                </Tag>
              </Tooltip>
              {onRefreshRemote && (
                <Button
                  size="small"
                  type="link"
                  icon={<CloudDownloadOutlined />}
                  className="!h-auto !p-0 !text-xs"
                  loading={refreshingRemote}
                  onClick={() => onRefreshRemote(detail.name)}
                >
                  重新拉取
                </Button>
              )}
            </Space>
          )}
        </Space>

        {detail?.remoteError && (
          <Alert
            className="shrink-0 !py-1.5"
            type="warning"
            showIcon
            message={`远端脚本拉取失败：${detail.remoteError}`}
          />
        )}

        {(!localCheck.valid || (remoteCheck && !remoteCheck.valid)) && (
          <Alert
            className="shrink-0 !py-1.5"
            type="error"
            showIcon
            message={
              !localCheck.valid
                ? `本地语法错误：${localCheck.error}`
                : `远程 QuickJS 校验失败：${remoteCheck?.error}`
            }
          />
        )}

        <div className="flex min-h-[240px] flex-1 flex-col overflow-hidden">
          <CodeEditor
            value={loadingDetail ? "// 正在加载脚本内容..." : content}
            onChange={handleContentChange}
            language="javascript"
            readOnly={loadingDetail}
            fillHeight
            showToolbar
            title="QuickJS 源码"
            toolbarExtra={syntaxBadge}
            defaultWrap={false}
          />
        </div>

        {(runError || runResult) && (
          <div className="flex max-h-[32%] shrink-0 flex-col gap-2 overflow-auto rounded border border-black/10 p-2.5 text-xs dark:border-white/10">
            {runError && (
              <Alert
                type="error"
                showIcon
                message="试跑失败"
                description={runError}
                className="shrink-0"
              />
            )}
            {runResult && (
              <>
                <div className="flex shrink-0 flex-wrap items-center justify-between gap-2">
                  <Space size={8}>
                    <Tag color={runResult.scriptOk ? "success" : "error"} className="!m-0">
                      {runResult.scriptOk ? "执行成功" : "执行失败"}
                    </Tag>
                    <span className="opacity-65">耗时 {runResult.durationMs} ms</span>
                    {runResult.error && (
                      <Typography.Text type="danger">{runResult.error}</Typography.Text>
                    )}
                  </Space>
                  <Button
                    size="small"
                    type="link"
                    className="!h-auto !p-0 !text-xs"
                    onClick={() => {
                      setRunResult(null)
                      setRunError(null)
                    }}
                  >
                    收起结果
                  </Button>
                </div>
                {runResult.output != null && (
                  <pre className="mono m-0 max-h-28 shrink-0 overflow-auto rounded bg-black/[0.03] p-2 dark:bg-white/[0.04]">
                    {runResult.output}
                  </pre>
                )}
                {runResult.logs.length > 0 && (
                  <pre className="mono m-0 max-h-28 shrink-0 overflow-auto rounded bg-black/[0.03] p-2 dark:bg-white/[0.04]">
                    {runResult.logs.join("\n")}
                  </pre>
                )}
              </>
            )}
          </div>
        )}
      </div>
    </ResizableDrawer>
  )
}

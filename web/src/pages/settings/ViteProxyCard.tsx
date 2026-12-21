import { useEffect, useState } from "react"
import { Alert, App as AntdApp, Button, Card, Input, Space, Switch, Tag, Typography } from "antd"
import { LinkOutlined, ReloadOutlined, UndoOutlined } from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"

interface AdbDeviceEntry {
  serial: string
  state: string
}

interface ViteProxyConfigData {
  adbAutoConnect: boolean
  adbTargets: string[]
  defaultTarget: string
  knownLanIps: string[]
  adbDevices: AdbDeviceEntry[]
  current: {
    target: string
    mode: string
    serial: string | null
    debugApiState: "disabled" | "expired" | "enabled" | "unknown" | null
    summary: string
    healthy: boolean
    warning: string | null
  }
}

async function fetchViteProxyConfig(): Promise<ViteProxyConfigData | null> {
  try {
    const res = await fetch("/__fg_proxy/config", {
      headers: { Accept: "application/json" },
    })
    if (!res.ok) return null
    const ct = res.headers.get("content-type") || ""
    if (!ct.includes("application/json")) return null
    const json = (await res.json()) as { ok?: boolean; data?: ViteProxyConfigData }
    return json.ok && json.data ? json.data : null
  } catch {
    return null
  }
}

async function saveViteProxyConfig(body: {
  adbAutoConnect?: boolean
  adbTargets?: string
}): Promise<ViteProxyConfigData> {
  const res = await fetch("/__fg_proxy/config", {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "application/json" },
    body: JSON.stringify(body),
  })
  let json: { ok?: boolean; data?: ViteProxyConfigData; error?: string } | null = null
  try {
    json = (await res.json()) as { ok?: boolean; data?: ViteProxyConfigData; error?: string }
  } catch {
    json = null
  }
  if (!res.ok || !json?.ok || !json.data) {
    throw new Error(json?.error || `更新失败 (HTTP ${res.status})`)
  }
  return json.data
}

/**
 * Vite 开发代理与 ADB 自动重连配置卡片。
 * 仅在经由 Vite dev server 访问且 `/__fg_proxy/config` 可用时展示，手机内置托管模式自动隐藏。
 */
export function ViteProxyCard() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()

  const [targetsText, setTargetsText] = useState("")
  const [dirty, setDirty] = useState(false)

  const proxyQ = useQuery({
    queryKey: ["vite-proxy-config"],
    queryFn: fetchViteProxyConfig,
    enabled: import.meta.env.DEV,
    refetchInterval: (query) => (query.state.data ? 10_000 : false),
    retry: false,
  })

  const data = proxyQ.data

  useEffect(() => {
    if (data && !dirty) {
      setTargetsText(data.adbTargets.join(", "))
    }
  }, [data, dirty])

  const updateMutation = useMutation({
    mutationFn: saveViteProxyConfig,
    onSuccess: (next, vars) => {
      queryClient.setQueryData(["vite-proxy-config"], next)
      if (vars.adbTargets !== undefined) {
        setTargetsText(next.adbTargets.join(", "))
        setDirty(false)
      }
      if (next.current.healthy) {
        message.success(`代理已就绪：${next.current.summary}`)
        void queryClient.invalidateQueries({ queryKey: ["status"] })
        void queryClient.invalidateQueries({ queryKey: ["settings"] })
        void queryClient.invalidateQueries({ queryKey: ["components"] })
      } else {
        message.warning(
          next.current.warning || `配置已更新，但当前目标暂不可达：${next.current.summary}`,
        )
      }
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "保存代理配置失败"),
  })

  // 非 Vite 开发环境（如手机内置托管）静默隐藏
  if (!data) return null

  const statusTag = data.current.healthy
    ? { color: "success" as const, text: "已连通" }
    : data.current.mode === "adb"
      ? {
          color: "warning" as const,
          text:
            data.current.debugApiState === "disabled"
              ? "调试 API 未开启"
              : data.current.debugApiState === "expired"
                ? "调试 API 已过期"
                : "调试 API 未响应",
        }
      : { color: "error" as const, text: "暂不可达" }

  return (
    <Card
      size="small"
      title={
        <Space size={8} wrap>
          <span>开发代理与 ADB 自动重连 (Vite)</span>
          <Tag color={statusTag.color} className="!m-0">
            {statusTag.text}
          </Tag>
        </Space>
      }
      extra={
        <Button
          size="small"
          icon={<ReloadOutlined />}
          loading={updateMutation.isPending || proxyQ.isFetching}
          onClick={() => updateMutation.mutate({})}
        >
          立即重探
        </Button>
      }
    >
      <div className="flex flex-col gap-3 text-xs">
        <div className="flex flex-wrap items-center justify-between gap-2 rounded border border-black/10 bg-black/[0.02] px-2.5 py-2 dark:border-white/10 dark:bg-white/[0.03]">
          <div className="min-w-0 flex flex-col gap-1">
            <div className="opacity-65">当前生效目标</div>
            <div className="mono break-all font-medium">{data.current.summary}</div>
          </div>
          <Space size={6} className="shrink-0">
            <span className="opacity-75">断线自动重连</span>
            <Switch
              size="small"
              checked={data.adbAutoConnect}
              loading={updateMutation.isPending}
              onChange={(checked) => updateMutation.mutate({ adbAutoConnect: checked })}
            />
          </Space>
        </div>

        {data.current.warning && <Alert type="warning" showIcon title={data.current.warning} />}

        <div className="flex flex-col gap-1.5">
          <div className="flex flex-wrap items-center justify-between gap-1">
            <Typography.Text className="text-xs">
              ADB 自动重连目标（支持填端口号如 15553 或 host:port，逗号分隔多个）
            </Typography.Text>
            <Button
              size="small"
              type="link"
              icon={<UndoOutlined />}
              className="!h-auto !p-0 text-xs"
              onClick={() => {
                setTargetsText(data.defaultTarget)
                setDirty(true)
              }}
            >
              恢复默认 ({data.defaultTarget})
            </Button>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <Input
              size="small"
              value={targetsText}
              onChange={(e) => {
                setTargetsText(e.target.value)
                setDirty(true)
              }}
              onPressEnter={() => {
                if (!updateMutation.isPending) {
                  updateMutation.mutate({ adbTargets: targetsText })
                }
              }}
              placeholder={`如 ${data.defaultTarget} 或 10.11.11.117:5555, ${data.defaultTarget}`}
              className="mono min-w-0 flex-1"
            />
            <Button
              size="small"
              type="primary"
              icon={<LinkOutlined />}
              loading={updateMutation.isPending}
              onClick={() => updateMutation.mutate({ adbTargets: targetsText })}
            >
              保存并重连
            </Button>
          </div>
          <Typography.Text type="secondary" className="block text-[11px]">
            自动选址优先级：USB 直连 &gt; 同局域网直连 (:5555) &gt; 本机转发端口（环境变量
            FG_ADB_CONNECT 初始化，默认 {data.defaultTarget}）。
          </Typography.Text>
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          <span className="opacity-65">当前 ADB 设备:</span>
          {data.adbDevices.length === 0 ? (
            <Typography.Text type="secondary" className="text-xs">
              无在线设备
            </Typography.Text>
          ) : (
            data.adbDevices.map((d) => (
              <Tag
                key={d.serial}
                color={d.state === "device" ? "success" : d.state === "offline" ? "error" : "default"}
                className="mono !m-0"
              >
                {d.serial} ({d.state})
              </Tag>
            ))
          )}
          {data.knownLanIps.length > 0 && (
            <>
              <span className="ml-1 opacity-65">已记录局域网 IP:</span>
              {data.knownLanIps.map((ip) => (
                <Tag key={ip} className="mono !m-0">
                  {ip}:5555
                </Tag>
              ))}
            </>
          )}
        </div>
      </div>
    </Card>
  )
}

import { useState } from "react"
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Image,
  Segmented,
  Space,
  Tag,
  Typography,
} from "antd"
import { CameraOutlined, DownloadOutlined, MobileOutlined } from "@ant-design/icons"
import { useMutation, useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { ScreenshotData, ScreenshotSize } from "@/core/api/types"

const SIZE_OPTIONS: { label: string; value: ScreenshotSize }[] = [
  { label: "Small", value: "small" },
  { label: "Medium", value: "medium" },
  { label: "Large", value: "large" },
  { label: "原图", value: "original" },
]

async function probeAdbProxyAvailable(): Promise<boolean> {
  try {
    const res = await fetch("/__fg_proxy/config", { headers: { Accept: "application/json" } })
    if (!res.ok) return false
    const ct = res.headers.get("content-type") || ""
    return ct.includes("application/json")
  } catch {
    return false
  }
}

async function fetchAdbScreenshot(): Promise<ScreenshotData> {
  const res = await fetch("/__fg_proxy/adb-screenshot", { headers: { Accept: "application/json" } })
  let json: { ok?: boolean; data?: ScreenshotData; error?: string } | null = null
  try {
    json = (await res.json()) as { ok?: boolean; data?: ScreenshotData; error?: string }
  } catch {
    json = null
  }
  if (!res.ok || !json?.ok || !json.data) {
    throw new Error(json?.error || `ADB 截图失败 (HTTP ${res.status})`)
  }
  return json.data
}

export default function ScreenshotPage() {
  const { message } = AntdApp.useApp()
  const [shotSize, setShotSize] = useState<ScreenshotSize>("small")
  const [screenshot, setScreenshot] = useState<(ScreenshotData & { source: "app" | "adb" }) | null>(
    null,
  )

  const adbProxyQ = useQuery({
    queryKey: ["vite-proxy-adb-available"],
    queryFn: probeAdbProxyAvailable,
    enabled: import.meta.env.DEV,
    staleTime: 30_000,
    retry: false,
  })

  const shotMutation = useMutation({
    mutationFn: (size: ScreenshotSize) => debugApi.getScreenshot({ size }),
    onSuccess: (data) => setScreenshot({ ...data, source: "app" }),
    onError: (err) => message.error(err instanceof Error ? err.message : "截图失败"),
  })

  const adbShotMutation = useMutation({
    mutationFn: fetchAdbScreenshot,
    onSuccess: (data) => setScreenshot({ ...data, source: "adb" }),
    onError: (err) => message.error(err instanceof Error ? err.message : "ADB 截图失败"),
  })

  const dataUrl = screenshot ? `data:${screenshot.mimeType};base64,${screenshot.base64}` : null
  const busy = shotMutation.isPending || adbShotMutation.isPending

  const downloadScreenshot = () => {
    if (!screenshot || !dataUrl) return
    const a = document.createElement("a")
    a.href = dataUrl
    a.download = `flowgate-${screenshot.source}-${screenshot.size}-${Date.now()}.${screenshot.format}`
    a.click()
  }

  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          App 实时截图
        </Typography.Title>
        <Typography.Text type="secondary" className="mono text-xs">
          /api/debug/screenshot{adbProxyQ.data ? " · /__fg_proxy/adb-screenshot" : ""}
        </Typography.Text>
      </div>

      <Card size="small">
        <div className="flex flex-col gap-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <Segmented<ScreenshotSize>
              size="small"
              value={shotSize}
              onChange={setShotSize}
              options={SIZE_OPTIONS}
            />
            <Space wrap size="small">
              <Button
                type="primary"
                size="small"
                icon={<CameraOutlined />}
                loading={shotMutation.isPending}
                disabled={busy && !shotMutation.isPending}
                onClick={() => shotMutation.mutate(shotSize)}
              >
                App 截图
              </Button>
              {adbProxyQ.data && (
                <Button
                  size="small"
                  icon={<MobileOutlined />}
                  loading={adbShotMutation.isPending}
                  disabled={busy && !adbShotMutation.isPending}
                  onClick={() => adbShotMutation.mutate()}
                >
                  ADB 整机截图
                </Button>
              )}
              {screenshot && (
                <Button size="small" icon={<DownloadOutlined />} onClick={downloadScreenshot}>
                  下载图片
                </Button>
              )}
            </Space>
          </div>

          {!screenshot ? (
            <Alert
              type="info"
              showIcon
              title={
                adbProxyQ.data
                  ? "「App 截图」截取当前页面及内置弹窗/浮层；「ADB 整机截图」经开发机 ADB 捕获整屏原图（含输入法、通知栏及系统权限弹窗）。"
                  : "点击「App 截图」即可获取 App 前台页面及浮层弹窗截图（默认 small 480px JPEG 压缩，点击图片可放大预览）。"
              }
            />
          ) : (
            <div className="flex flex-col gap-3">
              <div className="flex flex-wrap items-center gap-1.5">
                <Tag color={screenshot.source === "adb" ? "purple" : "blue"} className="!m-0">
                  {screenshot.source === "adb" ? "ADB 整机" : "App 内截图"}
                </Tag>
                <Tag color="blue" className="!m-0 max-w-full !whitespace-normal break-all">
                  {screenshot.activity}
                </Tag>
                <Tag className="!m-0">
                  {screenshot.width} × {screenshot.height}
                </Tag>
                <Tag className="!m-0">{(screenshot.sizeBytes / 1024).toFixed(1)} KB</Tag>
                <Tag className="!m-0">{screenshot.elapsedMs} ms</Tag>
              </div>
              <div className="flex justify-center rounded border border-black/10 bg-black/[0.03] p-2 sm:p-3 dark:border-white/10 dark:bg-white/[0.03]">
                <Image
                  src={dataUrl!}
                  alt="App Screenshot"
                  className="rounded shadow"
                  style={{ maxHeight: "72vh", maxWidth: "100%", objectFit: "contain" }}
                />
              </div>
            </div>
          )}
        </div>
      </Card>
    </div>
  )
}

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
import { CameraOutlined, DownloadOutlined } from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { ScreenshotData, ScreenshotSize } from "@/core/api/types"

const SIZE_OPTIONS: { label: string; value: ScreenshotSize }[] = [
  { label: "Small", value: "small" },
  { label: "Medium", value: "medium" },
  { label: "Large", value: "large" },
  { label: "原图", value: "original" },
]

export default function ScreenshotPage() {
  const { message } = AntdApp.useApp()
  const [shotSize, setShotSize] = useState<ScreenshotSize>("small")
  const [screenshot, setScreenshot] = useState<ScreenshotData | null>(null)

  const shotMutation = useMutation({
    mutationFn: (size: ScreenshotSize) => debugApi.getScreenshot({ size }),
    onSuccess: (data) => setScreenshot(data),
    onError: (err) => message.error(err instanceof Error ? err.message : "截图失败"),
  })

  const dataUrl = screenshot ? `data:${screenshot.mimeType};base64,${screenshot.base64}` : null

  const downloadScreenshot = () => {
    if (!screenshot || !dataUrl) return
    const a = document.createElement("a")
    a.href = dataUrl
    a.download = `flowgate-${screenshot.size}-${Date.now()}.${screenshot.format}`
    a.click()
  }

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          App 实时截图
        </Typography.Title>
        <Typography.Text type="secondary" className="mono text-xs">
          /api/debug/screenshot
        </Typography.Text>
      </div>

      <Card size="small">
        <div className="space-y-4">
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
                onClick={() => shotMutation.mutate(shotSize)}
              >
                截取当前页
              </Button>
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
              title="点击「截取当前页」即可获取 App 前台页面截图（默认 small 480px JPEG 压缩，点击图片可放大预览）。"
            />
          ) : (
            <div className="space-y-3">
              <div className="flex flex-wrap items-center gap-1.5">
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

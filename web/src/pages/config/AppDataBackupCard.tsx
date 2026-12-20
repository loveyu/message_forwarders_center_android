import { useRef, useState } from "react"
import { DownloadOutlined, UploadOutlined } from "@ant-design/icons"
import { App as AntdApp, Button, Card, Checkbox, Space, Typography } from "antd"
import { DebugApiError, debugRawFetch } from "@/core/api/client"
import type { ApiEnvelope } from "@/core/api/types"

interface BackupImportResult {
  restoredCount: number
  restoredBytes: number
  includePlugins: boolean
  restartRecommended: boolean
  message: string
}

/** 应用私有数据（shared_prefs、databases、files）导出与恢复卡片。 */
export function AppDataBackupCard() {
  const { message } = AntdApp.useApp()
  const fileInputRef = useRef<HTMLInputElement>(null)
  const [includePlugins, setIncludePlugins] = useState(false)
  const [exporting, setExporting] = useState(false)
  const [importing, setImporting] = useState(false)

  const handleExport = async () => {
    setExporting(true)
    try {
      const qs = new URLSearchParams({ includePlugins: String(includePlugins) }).toString()
      const res = await debugRawFetch(`/api/debug/backup/export?${qs}`)
      if (!res.ok) {
        const payload = (await res.json().catch(() => null)) as { error?: string } | null
        throw new DebugApiError(payload?.error || `导出失败 (HTTP ${res.status})`, res.status)
      }
      const disp = res.headers.get("Content-Disposition") || ""
      const match = disp.match(/filename="([^"]+)"/)
      const filename = match?.[1] || "mfca-backup.zip"
      const blob = await res.blob()
      const url = URL.createObjectURL(blob)
      const a = document.createElement("a")
      a.href = url
      a.download = filename
      document.body.appendChild(a)
      a.click()
      a.remove()
      window.setTimeout(() => URL.revokeObjectURL(url), 1000)
      message.success(`已导出备份: ${filename}`)
    } catch (err) {
      message.error(err instanceof Error ? err.message : "导出失败")
    } finally {
      setExporting(false)
    }
  }

  const handleImportFile = async (file: File) => {
    setImporting(true)
    try {
      const res = await debugRawFetch("/api/debug/backup/import", {
        method: "POST",
        headers: {
          Accept: "application/json",
          "Content-Type": "application/zip",
        },
        body: file,
      })
      const payload = (await res.json().catch(() => null)) as ApiEnvelope<BackupImportResult> | null
      if (!res.ok || !payload || !payload.ok || !payload.data) {
        throw new DebugApiError(payload?.error ?? `恢复失败 (HTTP ${res.status})`, res.status)
      }
      message.success(`已恢复 ${payload.data.restoredCount} 个文件，请重启 App 生效`)
    } catch (err) {
      message.error(err instanceof Error ? err.message : "恢复失败")
    } finally {
      setImporting(false)
    }
  }

  return (
    <Card size="small" title="应用数据备份与恢复" className="mt-3">
      <Space direction="vertical" size="small" className="w-full">
        <Typography.Text type="secondary" className="text-xs">
          打包 shared_prefs、databases 与 files/app_check_targets.json（含配置 URL/Token 等敏感数据，请妥善保存）。恢复后需重启 App 生效；系统级授权（通知、存储、VPN）需手动重新开启。
        </Typography.Text>
        <Checkbox
          checked={includePlugins}
          onChange={(e) => setIncludePlugins(e.target.checked)}
        >
          包含插件 .so 文件（体积可能较大）
        </Checkbox>
        <Space wrap>
          <Button
            icon={<DownloadOutlined />}
            loading={exporting}
            onClick={() => void handleExport()}
          >
            导出数据
          </Button>
          <input
            ref={fileInputRef}
            type="file"
            accept=".zip"
            className="hidden"
            onChange={(e) => {
              const file = e.target.files?.[0]
              if (file) void handleImportFile(file)
              e.target.value = ""
            }}
          />
          <Button
            icon={<UploadOutlined />}
            loading={importing}
            onClick={() => fileInputRef.current?.click()}
          >
            恢复数据
          </Button>
        </Space>
      </Space>
    </Card>
  )
}

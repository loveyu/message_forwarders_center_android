import { useState } from "react"
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Col,
  Divider,
  InputNumber,
  Popconfirm,
  Row,
  Segmented,
  Select,
  Space,
  Switch,
  Tag,
  Typography,
} from "antd"
import {
  CameraOutlined,
  ClockCircleOutlined,
  DeleteOutlined,
  DownloadOutlined,
  PoweroffOutlined,
} from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { ScreenshotData, ScreenshotSize } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { ViteProxyCard } from "./settings/ViteProxyCard"

function SettingSwitchRow({
  label,
  checked,
  loading,
  onChange,
}: {
  label: string
  checked: boolean
  loading?: boolean
  onChange: (next: boolean) => void
}) {
  return (
    <div className="flex items-center justify-between gap-3 py-1.5">
      <Typography.Text className="min-w-0 flex-1 break-words">{label}</Typography.Text>
      <Switch className="shrink-0" checked={checked} loading={loading} onChange={onChange} />
    </div>
  )
}

export default function SettingsPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)

  const [extendMinutes, setExtendMinutes] = useState<number>(60)
  const [shotSize, setShotSize] = useState<ScreenshotSize>("small")
  const [screenshot, setScreenshot] = useState<ScreenshotData | null>(null)

  const settingsQ = useQuery({
    queryKey: ["settings"],
    queryFn: () => debugApi.getSettings(),
    enabled: Boolean(token),
  })

  const patchMutation = useMutation({
    mutationFn: (patch: Record<string, unknown>) => debugApi.updateSettings(patch),
    onSuccess: (res) => {
      queryClient.setQueryData(["settings"], res.settings)
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      message.success(`已更新: ${res.updated.join(", ")}`)
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "更新设置失败"),
  })

  const actionMutation = useMutation({
    mutationFn: ({ action, extra }: { action: string; extra?: Record<string, unknown> }) =>
      debugApi.runAction(action, extra),
    onSuccess: (_, vars) => {
      message.success(`已执行: ${vars.action}`)
      void queryClient.invalidateQueries({ queryKey: ["settings"] })
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["backups"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "操作失败"),
  })

  const shotMutation = useMutation({
    mutationFn: (size: ScreenshotSize) => debugApi.getScreenshot({ size }),
    onSuccess: (data) => setScreenshot(data),
    onError: (err) => message.error(err instanceof Error ? err.message : "截图失败"),
  })

  const s = settingsQ.data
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
      <Typography.Title level={4} className="!mb-0">
        系统设置与实时截图
      </Typography.Title>

      <ViteProxyCard />

      <Row gutter={[12, 12]}>
        <Col xs={24} lg={12} className="space-y-4">
          <Card size="small" title="App 运行与转发开关" loading={settingsQ.isLoading}>
            {s && (
              <div>
                <SettingSwitchRow
                  label="启用消息接收 (receivingEnabled)"
                  checked={s.receivingEnabled}
                  onChange={(v) => patchMutation.mutate({ receivingEnabled: v })}
                />
                <SettingSwitchRow
                  label="启用消息转发 (forwardingEnabled)"
                  checked={s.forwardingEnabled}
                  onChange={(v) => patchMutation.mutate({ forwardingEnabled: v })}
                />
                <SettingSwitchRow
                  label="CPU 唤醒锁 (wakeLockEnabled)"
                  checked={s.wakeLockEnabled}
                  onChange={(v) => patchMutation.mutate({ wakeLockEnabled: v })}
                />
                <SettingSwitchRow
                  label="WiFi 锁 (wifiLockEnabled)"
                  checked={s.wifiLockEnabled}
                  onChange={(v) => patchMutation.mutate({ wifiLockEnabled: v })}
                />
                <Divider className="!my-2" />
                <SettingSwitchRow
                  label="开机自启 (autoStart)"
                  checked={s.autoStart}
                  onChange={(v) => patchMutation.mutate({ autoStart: v })}
                />
                <SettingSwitchRow
                  label="显示底部导航标签 (showTabLabel)"
                  checked={s.showTabLabel}
                  onChange={(v) => patchMutation.mutate({ showTabLabel: v })}
                />
                <SettingSwitchRow
                  label="配置下载忽略 HTTPS 证书 (insecureConfigDownload)"
                  checked={s.insecureConfigDownload}
                  onChange={(v) => patchMutation.mutate({ insecureConfigDownload: v })}
                />
                <div className="flex items-center justify-between gap-3 py-1.5">
                  <Typography.Text className="min-w-0 flex-1">App 主题模式</Typography.Text>
                  <Select
                    size="small"
                    value={s.themeMode}
                    style={{ width: 120 }}
                    onChange={(v) => patchMutation.mutate({ themeMode: v })}
                    options={[
                      { label: "跟随系统", value: "auto" },
                      { label: "浅色", value: "light" },
                      { label: "深色", value: "dark" },
                    ]}
                  />
                </div>
              </div>
            )}
          </Card>

          <Card size="small" title="日志、调试 API 与维护" loading={settingsQ.isLoading}>
            {s && (
              <div className="space-y-3">
                <div className="flex items-center justify-between">
                  <Typography.Text>日志等级</Typography.Text>
                  <Select
                    size="small"
                    value={s.logLevel}
                    style={{ width: 120 }}
                    onChange={(v) => patchMutation.mutate({ logLevel: v })}
                    options={["DEBUG", "INFO", "WARN", "ERROR"].map((l) => ({ label: l, value: l }))}
                  />
                </div>
                <SettingSwitchRow
                  label="写入文件日志 (logToFile)"
                  checked={s.logToFile}
                  onChange={(v) => patchMutation.mutate({ logToFile: v })}
                />
                <SettingSwitchRow
                  label="全量输出到 Logcat (logToLogcatAll)"
                  checked={s.logToLogcatAll}
                  onChange={(v) => patchMutation.mutate({ logToLogcatAll: v })}
                />
                <div className="flex items-center justify-between gap-3">
                  <Typography.Text className="min-w-0 flex-1">最大日志缓存行数</Typography.Text>
                  <InputNumber
                    size="small"
                    min={100}
                    max={20000}
                    step={500}
                    defaultValue={s.maxLogLines}
                    onBlur={(e) => {
                      const val = Number(e.target.value)
                      if (val >= 100 && val <= 20000 && val !== s.maxLogLines) {
                        patchMutation.mutate({ maxLogLines: val })
                      }
                    }}
                  />
                </div>

                <SettingSwitchRow
                  label="调试期实时调用链采集 (SQLite)"
                  checked={s.debugTraceEnabled ?? true}
                  onChange={(v) => patchMutation.mutate({ debugTraceEnabled: v })}
                />
                <div className="flex items-center justify-between gap-3">
                  <Typography.Text className="min-w-0 flex-1">调用链最大保留条数</Typography.Text>
                  <InputNumber
                    size="small"
                    min={50}
                    max={5000}
                    step={100}
                    defaultValue={s.debugTraceMaxRecords ?? 500}
                    onBlur={(e) => {
                      const val = Number(e.target.value)
                      if (val >= 50 && val <= 5000 && val !== (s.debugTraceMaxRecords ?? 500)) {
                        patchMutation.mutate({ debugTraceMaxRecords: val })
                      }
                    }}
                  />
                </div>

                <Divider className="!my-2" />
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <Space size="small">
                    <Typography.Text>延长调试 API:</Typography.Text>
                    <InputNumber
                      size="small"
                      min={1}
                      max={1440}
                      value={extendMinutes}
                      onChange={(v) => setExtendMinutes(v ?? 60)}
                      addonAfter="分钟"
                      style={{ width: 130 }}
                    />
                  </Space>
                  <Space size="small">
                    <Button
                      size="small"
                      type="primary"
                      icon={<ClockCircleOutlined />}
                      onClick={() =>
                        actionMutation.mutate({
                          action: "extendDebugApi",
                          extra: { minutes: extendMinutes },
                        })
                      }
                    >
                      延长
                    </Button>
                    <Popconfirm
                      title="关闭远程调试 API 后，当前网页将立即断开连接，确认关闭？"
                      onConfirm={() => actionMutation.mutate({ action: "disableDebugApi" })}
                    >
                      <Button size="small" danger icon={<PoweroffOutlined />}>
                        立即关闭
                      </Button>
                    </Popconfirm>
                  </Space>
                </div>

                <Divider className="!my-2" />
                <Space wrap>
                  <Popconfirm
                    title="清理内存及持久化文件日志？"
                    onConfirm={() => actionMutation.mutate({ action: "clearAllLogs" })}
                  >
                    <Button size="small" icon={<DeleteOutlined />}>
                      清空全部日志
                    </Button>
                  </Popconfirm>
                  <Popconfirm
                    title={`清理 ${s.iconCache.count} 个图标缓存 (${(s.iconCache.sizeBytes / 1024).toFixed(1)} KB)？`}
                    onConfirm={() => actionMutation.mutate({ action: "clearIconCache" })}
                  >
                    <Button size="small" icon={<DeleteOutlined />}>
                      清空图标缓存 ({s.iconCache.count})
                    </Button>
                  </Popconfirm>
                  <Popconfirm
                    title={`清理全部 ${s.backupCount} 份历史配置备份？`}
                    onConfirm={() => actionMutation.mutate({ action: "clearBackups" })}
                  >
                    <Button size="small" danger icon={<DeleteOutlined />}>
                      清空配置备份 ({s.backupCount})
                    </Button>
                  </Popconfirm>
                </Space>
              </div>
            )}
          </Card>
        </Col>

        <Col xs={24} lg={12}>
          <Card
            size="small"
            title="App 实时截图 (/api/debug/screenshot)"
            extra={
              <Space wrap size="small">
                <Segmented<ScreenshotSize>
                  size="small"
                  value={shotSize}
                  onChange={setShotSize}
                  options={[
                    { label: "Small", value: "small" },
                    { label: "Medium", value: "medium" },
                    { label: "Large", value: "large" },
                    { label: "原图", value: "original" },
                  ]}
                />
                <Button
                  type="primary"
                  size="small"
                  icon={<CameraOutlined />}
                  loading={shotMutation.isPending}
                  onClick={() => shotMutation.mutate(shotSize)}
                >
                  截取当前页
                </Button>
              </Space>
            }
          >
            {!screenshot ? (
              <Alert
                type="info"
                showIcon
                message="点击右上角「截取当前页」即可获取 App 前台页面截图（默认 small 480px JPEG 压缩）。"
              />
            ) : (
              <div className="space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <Space wrap size={4}>
                    <Tag color="blue">{screenshot.activity}</Tag>
                    <Tag>{screenshot.width} × {screenshot.height}</Tag>
                    <Tag>{(screenshot.sizeBytes / 1024).toFixed(1)} KB</Tag>
                    <Tag>{screenshot.elapsedMs} ms</Tag>
                  </Space>
                  <Button size="small" icon={<DownloadOutlined />} onClick={downloadScreenshot}>
                    下载图片
                  </Button>
                </div>
                <div className="flex justify-center rounded border border-black/10 bg-black/[0.03] p-2 dark:border-white/10 dark:bg-white/[0.03]">
                  <img
                    src={dataUrl!}
                    alt="App Screenshot"
                    className="max-h-[620px] max-w-full rounded object-contain shadow"
                  />
                </div>
              </div>
            )}
          </Card>
        </Col>
      </Row>
    </div>
  )
}

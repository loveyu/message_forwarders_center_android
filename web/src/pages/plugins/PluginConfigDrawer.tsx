import { useRef } from "react"
import { Alert, App as AntdApp, Button, Descriptions, Empty, Space, Spin, Tag, Typography } from "antd"
import { CloudDownloadOutlined, CopyOutlined, ReloadOutlined } from "@ant-design/icons"
import { useQuery } from "@tanstack/react-query"
import { CodeBlock } from "@/components/CodeBlock"
import { copyCodeText } from "@/components/codeTextUtils"
import { ResizableDrawer } from "@/components/ResizableDrawer"
import { debugApi } from "@/core/api/endpoints"
import type { PluginSlotItem } from "@/core/api/types"

interface PluginConfigDrawerProps {
  slotItem: PluginSlotItem | null
  refreshing: boolean
  onClose: () => void
  onRefreshRemote: (slotItem: PluginSlotItem) => Promise<void>
}

function formatBytes(bytes: number): string {
  if (!bytes) return "0 B"
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

function formatTime(ms: number): string {
  if (!ms) return "-"
  return new Date(ms).toLocaleString("zh-CN", { hour12: false })
}

export function PluginConfigDrawer({
  slotItem,
  refreshing,
  onClose,
  onRefreshRemote,
}: PluginConfigDrawerProps) {
  const { message } = AntdApp.useApp()
  const activeSlotKey = slotItem ? `${slotItem.kind}-${slotItem.slot}` : null
  const activeSlotKeyRef = useRef<string | null>(activeSlotKey)
  activeSlotKeyRef.current = activeSlotKey

  const configQuery = useQuery({
    queryKey: ["plugin-config", slotItem?.kind, slotItem?.slot],
    queryFn: ({ signal }) =>
      debugApi.getPluginConfig(
        { kind: slotItem!.kind, slot: slotItem!.slot },
        { signal },
      ),
    enabled: Boolean(slotItem),
    retry: false,
  })

  const data = configQuery.data

  const handleRefreshRemote = async () => {
    if (!slotItem) return
    const targetKey = `${slotItem.kind}-${slotItem.slot}`
    try {
      await onRefreshRemote(slotItem)
    } catch {
      // 错误提示已由外层 mutation.onError 处理，这里避免未捕获 Promise rejection
      return
    }
    if (activeSlotKeyRef.current === targetKey) {
      void configQuery.refetch()
    }
  }

  const handleCopyConfigUrl = async (url: string) => {
    const ok = await copyCodeText(url)
    if (ok) {
      message.success("已复制远程配置地址")
    } else {
      message.warning("复制失败，请手动选中复制")
    }
  }

  return (
    <ResizableDrawer
      open={Boolean(slotItem)}
      onClose={onClose}
      storageKey="fg.drawer.pluginConfig.width"
      defaultWidth={760}
      title={
        slotItem ? (
          <Space size={8}>
            <Tag color={slotItem.kind === "input" ? "cyan" : "purple"}>
              {slotItem.kind.toUpperCase()}
            </Tag>
            <span>Slot {slotItem.slot} 插件配置</span>
          </Space>
        ) : (
          "插件配置"
        )
      }
      extra={
        slotItem && (
          <Space size={8}>
            <Button
              size="small"
              icon={<ReloadOutlined />}
              loading={configQuery.isFetching}
              onClick={() => void configQuery.refetch()}
            >
              刷新视图
            </Button>
            {slotItem.configUrl && (
              <Button
                size="small"
                type="primary"
                icon={<CloudDownloadOutlined />}
                loading={refreshing}
                onClick={() => void handleRefreshRemote()}
              >
                拉取最新远程配置
              </Button>
            )}
          </Space>
        )
      }
    >
      {configQuery.isPending ? (
        <div className="flex justify-center py-12">
          <Spin />
        </div>
      ) : configQuery.isError ? (
        <Alert
          type="error"
          showIcon
          title="读取插件配置失败"
          description={
            configQuery.error instanceof Error
              ? configQuery.error.message
              : "请确认手机端 FlowGate 已更新到支持 /api/debug/plugins/config 的版本"
          }
        />
      ) : data ? (
        <div className="flex flex-col gap-4">
          <Descriptions size="small" bordered column={1}>
            <Descriptions.Item label="插件名称">
              <Space size={6}>
                <Typography.Text code>{data.pluginName}</Typography.Text>
                <Tag color={data.loaded ? "success" : "warning"}>
                  {data.loaded ? "已加载" : "未加载"}
                </Tag>
                {data.hasConfigHeaders && <Tag color="geekblue">自定义请求头</Tag>}
              </Space>
            </Descriptions.Item>
            <Descriptions.Item label="远程地址">
              {data.configUrl ? (
                <div className="flex items-start justify-between gap-2">
                  <Typography.Text className="break-all text-xs">{data.configUrl}</Typography.Text>
                  <Button
                    size="small"
                    type="text"
                    icon={<CopyOutlined />}
                    aria-label="复制远程地址"
                    className="shrink-0"
                    onClick={() => void handleCopyConfigUrl(data.configUrl)}
                  />
                </div>
              ) : (
                <Typography.Text type="secondary">未配置 configUrl</Typography.Text>
              )}
            </Descriptions.Item>
            <Descriptions.Item label="本地缓存">
              <Space size={8} wrap>
                <Tag color={data.cached ? "processing" : "default"}>
                  {data.cached ? `已缓存 (${formatBytes(data.sizeBytes)})` : "未缓存"}
                </Tag>
                {data.updatedMs > 0 && (
                  <Typography.Text type="secondary" className="text-xs">
                    更新于 {formatTime(data.updatedMs)}
                  </Typography.Text>
                )}
              </Space>
              <div className="mt-1 break-all text-xs opacity-60">{data.cachePath}</div>
            </Descriptions.Item>
          </Descriptions>

          {data.error && (
            <Alert type="error" showIcon title="最近一次配置拉取/下发错误" description={data.error} />
          )}

          {data.content ? (
            <CodeBlock
              value={data.content}
              language="json"
              title="当前缓存配置（已规范化为 JSON）"
              maxHeight="calc(100vh - 340px)"
              defaultFormatted
              defaultWrap
            />
          ) : (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description="当前槽位暂无已缓存的插件配置"
            />
          )}
        </div>
      ) : null}
    </ResizableDrawer>
  )
}

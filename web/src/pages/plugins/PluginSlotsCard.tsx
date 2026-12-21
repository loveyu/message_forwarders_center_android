import { Button, Card, Table, Tag, Tooltip, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { CloudDownloadOutlined, EyeOutlined } from "@ant-design/icons"
import type { PluginSlotItem } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { formatPluginBytes, formatPluginTime } from "./format"
import { PluginSlotsMobileList, SlotStatsTags, SlotStatusTag } from "./PluginSlotsMobileList"

interface PluginSlotsCardProps {
  slots: PluginSlotItem[]
  loading?: boolean
  refreshingSlotKey?: string | "ALL" | null
  onViewConfig: (slotKey: string) => void
  onRefreshSlotConfig: (params: { kind: "input" | "output"; slot: number }) => void
}

/** 原生 Input/Output 插件槽位列表卡片（桌面固定列宽表格 + 移动端卡片）。 */
export function PluginSlotsCard({
  slots,
  loading,
  refreshingSlotKey,
  onViewConfig,
  onRefreshSlotConfig,
}: PluginSlotsCardProps) {
  const isMobile = useIsMobile()

  const columns: ColumnsType<PluginSlotItem> = [
    {
      title: "类型 / 槽位",
      key: "slot",
      width: 132,
      render: (_, r) => (
        <div className="flex items-center gap-1.5 whitespace-nowrap">
          <Tag color={r.kind === "input" ? "cyan" : "purple"} className="!m-0 shrink-0">
            {r.kind.toUpperCase()}
          </Tag>
          <Typography.Text strong>Slot {r.slot}</Typography.Text>
        </div>
      ),
    },
    {
      title: "状态",
      key: "status",
      width: 108,
      render: (_, r) => (
        <div className="flex flex-col items-start gap-1">
          <SlotStatusTag slot={r} />
          {r.capabilities.length > 0 && (
            <div className="flex flex-wrap gap-1">
              {r.capabilities.map((c) => (
                <Tag key={c} className="!m-0 !text-[10px] !leading-4">
                  {c}
                </Tag>
              ))}
            </div>
          )}
        </div>
      ),
    },
    {
      title: "绑定组件",
      dataIndex: "boundComponents",
      key: "boundComponents",
      width: 145,
      render: (list: string[]) =>
        list.length === 0 ? (
          <Typography.Text type="secondary">-</Typography.Text>
        ) : (
          <div className="flex flex-wrap gap-1">
            {list.map((name) => (
              <Tag key={name} className="!m-0 max-w-full truncate">
                {name}
              </Tag>
            ))}
          </div>
        ),
    },
    {
      title: "调用统计",
      key: "stats",
      width: 195,
      render: (_, r) => <SlotStatsTags slot={r} />,
    },
    {
      title: "平均耗时",
      key: "avgTimeMs",
      width: 88,
      render: (_, r) => (
        <span className="whitespace-nowrap">{r.stats.avgTimeMs.toFixed(2)} ms</span>
      ),
    },
    {
      title: "大小",
      dataIndex: "installedSizeBytes",
      key: "size",
      width: 88,
      render: (v: number) => <span className="whitespace-nowrap">{formatPluginBytes(v)}</span>,
    },
    {
      title: "来源 / 配置 / 错误",
      key: "source",
      render: (_, r) => {
        const slotKey = `${r.kind}-${r.slot}`
        const slotRefreshing = refreshingSlotKey === "ALL" || refreshingSlotKey === slotKey
        return (
          <div className="flex min-w-0 flex-col gap-1 text-xs">
            {r.configuredUrl && (
              <Tooltip title={r.configuredUrl}>
                <div className="truncate opacity-85">{r.configuredUrl}</div>
              </Tooltip>
            )}
            {(r.configUrl || r.configCached) && (
              <div className="flex flex-col gap-0.5">
                <div className="flex flex-wrap items-center gap-2">
                  <Tag
                    color={r.configCached ? "processing" : "default"}
                    className="!m-0 !text-[11px]"
                  >
                    {r.configCached
                      ? `配置已缓存 (${formatPluginBytes(r.configSizeBytes ?? 0)})`
                      : "配置未缓存"}
                  </Tag>
                  {r.configUpdatedMs ? (
                    <span className="opacity-60">更新于 {formatPluginTime(r.configUpdatedMs)}</span>
                  ) : null}
                  <Button
                    size="small"
                    type="link"
                    icon={<EyeOutlined />}
                    className="!h-auto !p-0 !text-xs"
                    onClick={() => onViewConfig(slotKey)}
                  >
                    查看配置
                  </Button>
                  {r.configUrl && (
                    <Button
                      size="small"
                      type="link"
                      icon={<CloudDownloadOutlined />}
                      className="!h-auto !p-0 !text-xs"
                      loading={slotRefreshing}
                      onClick={() => onRefreshSlotConfig({ kind: r.kind, slot: r.slot })}
                    >
                      更新配置
                    </Button>
                  )}
                </div>
                {r.configUrl && (
                  <Tooltip title={r.configUrl}>
                    <div className="truncate opacity-65">configUrl: {r.configUrl}</div>
                  </Tooltip>
                )}
              </div>
            )}
            <Tooltip title={r.installedPath}>
              <div className="mono truncate opacity-50">{r.installedPath}</div>
            </Tooltip>
            {r.error && (
              <Typography.Text type="danger" className="break-words">
                {r.error}
              </Typography.Text>
            )}
            {r.configError && (
              <Typography.Text type="danger" className="break-words">
                {r.configError}
              </Typography.Text>
            )}
          </div>
        )
      },
    },
  ]

  return (
    <Card size="small" title={`插件槽位列表 (${slots.length})`}>
      {isMobile ? (
        <PluginSlotsMobileList
          slots={slots}
          loading={loading}
          refreshingSlotKey={refreshingSlotKey}
          onViewConfig={onViewConfig}
          onRefreshSlotConfig={onRefreshSlotConfig}
        />
      ) : (
        <Table
          size="small"
          tableLayout="fixed"
          rowKey={(r) => `${r.kind}-${r.slot}`}
          loading={loading}
          dataSource={slots}
          columns={columns}
          pagination={false}
          scroll={{ x: 1020 }}
          locale={{ emptyText: "当前配置未启用或安装任何原生插件" }}
        />
      )}
    </Card>
  )
}

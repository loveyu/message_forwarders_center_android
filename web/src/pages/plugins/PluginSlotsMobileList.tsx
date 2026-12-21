import { Button, Empty, Spin, Tag, Typography } from "antd"
import { CloudDownloadOutlined, EyeOutlined } from "@ant-design/icons"
import type { PluginSlotItem } from "@/core/api/types"
import { formatPluginBytes, formatPluginTime } from "./format"

interface PluginSlotsMobileListProps {
  slots: PluginSlotItem[]
  loading?: boolean
  refreshingSlotKey?: string | "ALL" | null
  onViewConfig: (slotKey: string) => void
  onRefreshSlotConfig: (params: { kind: "input" | "output"; slot: number }) => void
}

function isSlotRefreshing(
  refreshingSlotKey: string | "ALL" | null | undefined,
  slotKey: string,
): boolean {
  return refreshingSlotKey === "ALL" || refreshingSlotKey === slotKey
}

export function SlotStatusTag({ slot }: { slot: PluginSlotItem }) {
  return (
    <Tag color={slot.loaded ? "success" : slot.installed ? "warning" : "default"} className="!m-0">
      {slot.loaded ? "已加载" : slot.installed ? "未加载" : "未安装"}
    </Tag>
  )
}

export function SlotStatsTags({ slot }: { slot: PluginSlotItem }) {
  return (
    <div className="flex flex-wrap gap-1">
      <Tag className="!m-0">总 {slot.stats.callCount}</Tag>
      <Tag color="blue" className="!m-0">
        改 {slot.stats.modifyCount}
      </Tag>
      <Tag color="gold" className="!m-0">
        丢 {slot.stats.dropCount}
      </Tag>
      <Tag color="default" className="!m-0">
        过 {slot.stats.passCount}
      </Tag>
      {slot.stats.errorCount > 0 && (
        <Tag color="error" className="!m-0">
          错 {slot.stats.errorCount}
        </Tag>
      )}
    </div>
  )
}

/** 插件槽位列表移动端卡片视图。 */
export function PluginSlotsMobileList({
  slots,
  loading,
  refreshingSlotKey,
  onViewConfig,
  onRefreshSlotConfig,
}: PluginSlotsMobileListProps) {
  if (loading && slots.length === 0) {
    return (
      <div className="flex justify-center py-6">
        <Spin size="small" />
      </div>
    )
  }

  if (slots.length === 0) {
    return (
      <Empty
        image={Empty.PRESENTED_IMAGE_SIMPLE}
        description="当前配置未启用或安装任何原生插件"
      />
    )
  }

  return (
    <div className="flex flex-col gap-2.5">
      {slots.map((r) => {
        const slotKey = `${r.kind}-${r.slot}`
        return (
          <div
            key={slotKey}
            className="flex flex-col gap-2 rounded-lg border border-black/10 p-3 text-xs dark:border-white/10"
          >
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex items-center gap-1.5">
                <Tag color={r.kind === "input" ? "cyan" : "purple"} className="!m-0">
                  {r.kind.toUpperCase()}
                </Tag>
                <Typography.Text strong>Slot {r.slot}</Typography.Text>
              </div>
              <div className="flex flex-wrap items-center gap-1">
                <SlotStatusTag slot={r} />
                {r.capabilities.map((c) => (
                  <Tag key={c} className="!m-0 !text-[10px] !leading-4">
                    {c}
                  </Tag>
                ))}
              </div>
            </div>

            <SlotStatsTags slot={r} />

            <div className="flex flex-wrap items-center gap-x-4 gap-y-1">
              <span>
                <span className="opacity-60">平均耗时：</span>
                {r.stats.avgTimeMs.toFixed(2)} ms
              </span>
              <span>
                <span className="opacity-60">大小：</span>
                {formatPluginBytes(r.installedSizeBytes)}
              </span>
            </div>

            {r.boundComponents.length > 0 && (
              <div className="flex flex-wrap items-center gap-1">
                <span className="opacity-60">绑定组件：</span>
                {r.boundComponents.map((name) => (
                  <Tag key={name} className="!m-0">
                    {name}
                  </Tag>
                ))}
              </div>
            )}

            {(r.configUrl || r.configCached) && (
              <div className="flex flex-col gap-1 border-t border-black/5 pt-2 dark:border-white/10">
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
                </div>
                <div className="flex flex-wrap items-center gap-3">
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
                      loading={isSlotRefreshing(refreshingSlotKey, slotKey)}
                      onClick={() => onRefreshSlotConfig({ kind: r.kind, slot: r.slot })}
                    >
                      更新配置
                    </Button>
                  )}
                </div>
                {r.configUrl && (
                  <div className="break-all opacity-65">configUrl: {r.configUrl}</div>
                )}
              </div>
            )}

            <div className="flex flex-col gap-0.5 border-t border-black/5 pt-2 dark:border-white/10">
              {r.configuredUrl && <div className="break-all opacity-80">{r.configuredUrl}</div>}
              <div className="mono break-all opacity-50">{r.installedPath}</div>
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
          </div>
        )
      })}
    </div>
  )
}

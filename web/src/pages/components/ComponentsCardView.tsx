import { useMemo } from "react"
import { Badge, Button, Card, Empty, Space, Spin, Tag, Tooltip, Typography } from "antd"
import { CopyOutlined } from "@ant-design/icons"
import type { ComponentItem } from "@/core/api/types"
import {
  extractComponentSummary,
  getComponentHealth,
  getComponentKey,
  getTypeMeta,
  HEALTH_META,
} from "./componentHelpers"

interface ComponentsCardViewProps {
  items: ComponentItem[]
  loading?: boolean
  onSelect: (id: string) => void
  onCopyLink: (link: string) => void
}

export function ComponentsCardView({
  items,
  loading = false,
  onSelect,
  onCopyLink,
}: ComponentsCardViewProps) {
  const groups = useMemo(() => {
    const map = new Map<string, ComponentItem[]>()
    for (const item of items) {
      const list = map.get(item.type)
      if (list) list.push(item)
      else map.set(item.type, [item])
    }
    return Array.from(map.entries()).sort((a, b) => getTypeMeta(a[0]).order - getTypeMeta(b[0]).order)
  }, [items])

  if (loading && groups.length === 0) {
    return (
      <Card size="small">
        <div className="flex h-48 items-center justify-center">
          <Spin tip="正在加载组件状态..." />
        </div>
      </Card>
    )
  }

  if (groups.length === 0) {
    return (
      <Card size="small">
        <Empty description="没有符合筛选条件的组件" />
      </Card>
    )
  }

  return (
    <div className="flex flex-col gap-4">
      {groups.map(([type, list]) => {
        const meta = getTypeMeta(type)
        const runningCount = list.filter((i) => i.running).length
        const errorCount = list.filter((i) => Boolean(i.error)).length

        return (
          <Card
            key={type}
            size="small"
            title={
              <Space size={8}>
                <span
                  className="inline-block h-2.5 w-2.5 rounded-full"
                  style={{ backgroundColor: meta.dotColor }}
                />
                <span>{meta.label}</span>
                <Typography.Text type="secondary" className="text-xs font-normal">
                  运行 {runningCount} / {list.length}
                </Typography.Text>
                {errorCount > 0 && (
                  <Tag color="error" className="!m-0">
                    异常 {errorCount}
                  </Tag>
                )}
              </Space>
            }
          >
            <div className="grid grid-cols-[repeat(auto-fill,minmax(min(100%,300px),1fr))] gap-3">
              {list.map((item) => {
                const health = getComponentHealth(item)
                const healthMeta = HEALTH_META[health]
                const summary = extractComponentSummary(item)
                const firstLink = item.copyableLinks?.[0]

                const itemKey = getComponentKey(item)
                return (
                  <div
                    key={itemKey}
                    onClick={() => onSelect(itemKey)}
                    className={`flex cursor-pointer flex-col justify-between gap-2 rounded-lg border p-3 transition-colors ${
                      health === "error"
                        ? "border-red-400/70 bg-red-50/40 hover:border-red-500 dark:border-red-500/50 dark:bg-red-950/20"
                        : health === "stopped"
                          ? "border-amber-400/70 bg-amber-50/30 hover:border-amber-500 dark:border-amber-500/40 dark:bg-amber-950/20"
                          : "border-black/10 hover:border-blue-400 hover:bg-blue-50/25 dark:border-white/10 dark:hover:border-blue-500/70 dark:hover:bg-blue-950/25"
                    }`}
                  >
                    <div className="flex flex-col gap-1.5">
                      <div className="flex items-start justify-between gap-2">
                        <div className="min-w-0">
                          <div className="font-medium break-all">{item.name}</div>
                          {item.id !== item.name && (
                            <Typography.Text
                              type="secondary"
                              className="mono block truncate text-xs"
                              title={item.id}
                            >
                              {item.id}
                            </Typography.Text>
                          )}
                        </div>
                        <Tag color={healthMeta.tagColor} className="!m-0 shrink-0">
                          <Badge status={healthMeta.badgeStatus} text={healthMeta.label} />
                        </Tag>
                      </div>

                      {summary.badges.length > 0 && (
                        <Space wrap size={[4, 4]}>
                          {summary.badges.map((badge) => (
                            <Tag key={badge} className="!m-0 text-xs">
                              {badge}
                            </Tag>
                          ))}
                        </Space>
                      )}

                      {item.error ? (
                        <Typography.Text type="danger" className="mono block break-words text-xs">
                          {item.error}
                        </Typography.Text>
                      ) : !item.enabled && item.notEnabledReason ? (
                        <div className="flex flex-col gap-0.5 text-xs">
                          <Typography.Text type="warning" className="block break-words">
                            {item.notEnabledReason}
                          </Typography.Text>
                          {summary.primaryText && (
                            <Typography.Text type="secondary" className="mono block break-all">
                              {summary.primaryText}
                            </Typography.Text>
                          )}
                        </div>
                      ) : (
                        <div className="flex flex-col gap-0.5 text-xs">
                          {summary.primaryText && (
                            <Typography.Text className="mono block break-all">
                              {summary.primaryText}
                            </Typography.Text>
                          )}
                          {summary.secondaryText && (
                            <Typography.Text type="secondary" className="mono block break-all">
                              {summary.secondaryText}
                            </Typography.Text>
                          )}
                        </div>
                      )}
                    </div>

                    {firstLink && (
                      <div className="flex items-center justify-end border-t border-black/5 pt-2 dark:border-white/10">
                        <Tooltip title={`复制访问地址：${firstLink}`}>
                          <Button
                            size="small"
                            type="text"
                            icon={<CopyOutlined />}
                            onClick={(e) => {
                              e.stopPropagation()
                              onCopyLink(firstLink)
                            }}
                          >
                            复制地址
                          </Button>
                        </Tooltip>
                      </div>
                    )}
                  </div>
                )
              })}
            </div>
          </Card>
        )
      })}
    </div>
  )
}

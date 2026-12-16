import { useEffect, useMemo, useState } from "react"
import { Badge, Button, Card, Space, Table, Tag, Tooltip, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { ColumnWidthOutlined, CopyOutlined } from "@ant-design/icons"
import type { ComponentItem } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import {
  extractComponentSummary,
  getComponentHealth,
  getComponentKey,
  getTypeMeta,
  HEALTH_META,
} from "./componentHelpers"
import { ResizableHeaderCell, type ResizableHeaderCellProps } from "./ResizableHeaderCell"

type ResizableColKey = "type" | "name" | "status"

const STORAGE_KEY_COL_WIDTHS = "fg_components_col_widths"
const DEFAULT_COL_WIDTHS: Record<ResizableColKey, number> = {
  type: 130,
  name: 340,
  status: 118,
}

function readStoredColWidths(): Record<ResizableColKey, number> {
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY_COL_WIDTHS)
    if (!raw) return { ...DEFAULT_COL_WIDTHS }
    const parsed = JSON.parse(raw) as Partial<Record<ResizableColKey, number>>
    return {
      type:
        typeof parsed.type === "number" && parsed.type >= 90 && parsed.type <= 320
          ? parsed.type
          : DEFAULT_COL_WIDTHS.type,
      name:
        typeof parsed.name === "number" && parsed.name >= 180 && parsed.name <= 960
          ? parsed.name
          : DEFAULT_COL_WIDTHS.name,
      status:
        typeof parsed.status === "number" && parsed.status >= 90 && parsed.status <= 260
          ? parsed.status
          : DEFAULT_COL_WIDTHS.status,
    }
  } catch {
    return { ...DEFAULT_COL_WIDTHS }
  }
}

interface ComponentsTableViewProps {
  items: ComponentItem[]
  loading: boolean
  activeKey: string | null
  onSelect: (key: string) => void
  onCopyLink: (link: string) => void
}

export function ComponentsTableView({
  items,
  loading,
  activeKey,
  onSelect,
  onCopyLink,
}: ComponentsTableViewProps) {
  const isMobile = useIsMobile()
  const [colWidths, setColWidths] = useState<Record<ResizableColKey, number>>(() =>
    readStoredColWidths(),
  )

  useEffect(() => {
    try {
      window.localStorage.setItem(STORAGE_KEY_COL_WIDTHS, JSON.stringify(colWidths))
    } catch {
      // 忽略本地存储异常
    }
  }, [colWidths])

  const isCustomColWidth =
    colWidths.type !== DEFAULT_COL_WIDTHS.type ||
    colWidths.name !== DEFAULT_COL_WIDTHS.name ||
    colWidths.status !== DEFAULT_COL_WIDTHS.status

  const columns = useMemo<ColumnsType<ComponentItem>>(() => {
    const updateColWidth = (key: ResizableColKey, width: number) => {
      setColWidths((prev) => (prev[key] === width ? prev : { ...prev, [key]: width }))
    }
    const resetColWidth = (key: ResizableColKey) => {
      setColWidths((prev) => ({ ...prev, [key]: DEFAULT_COL_WIDTHS[key] }))
    }

    return [
      {
        title: "类型",
        dataIndex: "type",
        key: "type",
        width: colWidths.type,
        sorter: (a, b) => getTypeMeta(a.type).order - getTypeMeta(b.type).order,
        onHeaderCell: () =>
          ({
            resizableWidth: colWidths.type,
            minWidth: 96,
            maxWidth: 320,
            onResizeWidth: (w) => updateColWidth("type", w),
            onResetWidth: () => resetColWidth("type"),
          }) as ResizableHeaderCellProps,
        render: (type: string) => {
          const meta = getTypeMeta(type)
          return (
            <Tag color={meta.color} className="!m-0">
              {meta.shortLabel}
            </Tag>
          )
        },
      },
      {
        title: "名称",
        dataIndex: "name",
        key: "name",
        width: colWidths.name,
        sorter: (a, b) => a.name.localeCompare(b.name),
        onHeaderCell: () =>
          ({
            resizableWidth: colWidths.name,
            minWidth: 180,
            maxWidth: 960,
            onResizeWidth: (w) => updateColWidth("name", w),
            onResetWidth: () => resetColWidth("name"),
          }) as ResizableHeaderCellProps,
        render: (name: string, record) => (
          <div className="min-w-0 pr-2">
            <div className="truncate font-medium" title={name}>
              {name}
            </div>
            {record.id !== name && (
              <Typography.Text
                type="secondary"
                className="mono block truncate text-xs"
                title={record.id}
              >
                {record.id}
              </Typography.Text>
            )}
          </div>
        ),
      },
      {
        title: "状态",
        key: "status",
        width: colWidths.status,
        sorter: (a, b) => {
          const order = { error: 0, stopped: 1, running: 2, disabled: 3 }
          return order[getComponentHealth(a)] - order[getComponentHealth(b)]
        },
        onHeaderCell: () =>
          ({
            resizableWidth: colWidths.status,
            minWidth: 96,
            maxWidth: 260,
            onResizeWidth: (w) => updateColWidth("status", w),
            onResetWidth: () => resetColWidth("status"),
          }) as ResizableHeaderCellProps,
        render: (_, record) => {
          const healthMeta = HEALTH_META[getComponentHealth(record)]
          return (
            <Tag color={healthMeta.tagColor} className="!m-0">
              <Badge status={healthMeta.badgeStatus} text={healthMeta.label} />
            </Tag>
          )
        },
      },
      {
        title: "关键信息 / 详情",
        key: "summary",
        render: (_, record) => {
          const summary = extractComponentSummary(record)

          if (record.error) {
            return (
              <div className="space-y-1 text-xs">
                <Typography.Text type="danger" className="mono block break-words">
                  {record.error}
                </Typography.Text>
                {summary.primaryText && (
                  <Typography.Text type="secondary" className="mono block break-all">
                    {summary.primaryText}
                  </Typography.Text>
                )}
              </div>
            )
          }

          if (!record.enabled && record.notEnabledReason) {
            return (
              <div className="flex flex-wrap items-baseline gap-x-2.5 gap-y-1 text-xs">
                <Typography.Text type="warning" className="break-words">
                  {record.notEnabledReason}
                </Typography.Text>
                {summary.badges.length > 0 && (
                  <Space wrap size={4}>
                    {summary.badges.map((badge) => (
                      <Tag key={badge} className="!m-0 text-xs">
                        {badge}
                      </Tag>
                    ))}
                  </Space>
                )}
                {summary.primaryText && (
                  <Typography.Text type="secondary" className="mono break-all">
                    {summary.primaryText}
                  </Typography.Text>
                )}
                {summary.secondaryText && (
                  <Typography.Text type="secondary" className="mono">
                    · {summary.secondaryText}
                  </Typography.Text>
                )}
              </div>
            )
          }

          return (
            <div className="flex flex-wrap items-center gap-x-2.5 gap-y-1 text-xs">
              {summary.badges.map((badge) => (
                <Tag key={badge} className="!m-0 text-xs">
                  {badge}
                </Tag>
              ))}
              {summary.primaryText ? (
                <Typography.Text className="mono break-all">{summary.primaryText}</Typography.Text>
              ) : summary.badges.length === 0 ? (
                <Typography.Text type="secondary">-</Typography.Text>
              ) : null}
              {summary.secondaryText && (
                <Typography.Text type="secondary" className="mono break-all">
                  · {summary.secondaryText}
                </Typography.Text>
              )}
            </div>
          )
        },
      },
      {
        title: "操作",
        key: "actions",
        width: 84,
        align: "right",
        render: (_, record) => {
          const firstLink = record.copyableLinks?.[0]
          return (
            <Space size={4}>
              {firstLink && (
                <Tooltip title={`复制访问地址：${firstLink}`}>
                  <Button
                    size="small"
                    type="text"
                    icon={<CopyOutlined />}
                    onClick={(e) => {
                      e.stopPropagation()
                      onCopyLink(firstLink)
                    }}
                  />
                </Tooltip>
              )}
              <Button
                size="small"
                type="link"
                className="!px-1"
                onClick={(e) => {
                  e.stopPropagation()
                  onSelect(getComponentKey(record))
                }}
              >
                详情
              </Button>
            </Space>
          )
        },
      },
    ]
  }, [colWidths, onCopyLink, onSelect])

  return (
    <Card size="small" styles={{ body: { padding: 0 } }}>
      <div className="hidden items-center justify-between border-b border-black/5 px-3 py-1.5 text-xs sm:flex dark:border-white/10">
        <Typography.Text type="secondary" className="text-xs">
          拖动「类型 / 名称 / 状态」表头右边缘可调整列宽，双击边界恢复默认
        </Typography.Text>
        {isCustomColWidth && (
          <Button
            size="small"
            type="link"
            icon={<ColumnWidthOutlined />}
            className="!h-auto !p-0 text-xs"
            onClick={() => setColWidths({ ...DEFAULT_COL_WIDTHS })}
          >
            重置列宽
          </Button>
        )}
      </div>

      <Table<ComponentItem>
        size="small"
        rowKey={(record) => getComponentKey(record)}
        tableLayout="fixed"
        scroll={{
          x: Math.max(820, colWidths.type + colWidths.name + colWidths.status + 300),
        }}
        loading={loading}
        dataSource={items}
        locale={{ emptyText: loading ? "正在加载组件状态..." : "暂无数据" }}
        components={{
          header: {
            cell: ResizableHeaderCell,
          },
        }}
        pagination={{
          defaultPageSize: 50,
          pageSizeOptions: [20, 50, 100],
          showSizeChanger: !isMobile,
          showTotal: isMobile ? undefined : (total) => `共 ${total} 项`,
          style: { paddingRight: 16, paddingLeft: 16 },
        }}
        onRow={(record) => {
          const key = getComponentKey(record)
          return {
            onClick: () => onSelect(key),
            className:
              key === activeKey
                ? "cursor-pointer bg-blue-50/60 dark:bg-blue-950/35"
                : "cursor-pointer",
          }
        }}
        columns={columns}
      />
    </Card>
  )
}

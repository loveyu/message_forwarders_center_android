import { Badge, Button, Space, Tag, Tooltip, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { CopyOutlined } from "@ant-design/icons"
import type { ComponentItem } from "@/core/api/types"
import {
  extractComponentSummary,
  getComponentHealth,
  getComponentKey,
  getTypeMeta,
  HEALTH_META,
} from "./componentHelpers"
import type { ResizableHeaderCellProps } from "./ResizableHeaderCell"

export type ResizableColKey = "type" | "name" | "status"

export const STORAGE_KEY_COL_WIDTHS = "fg_components_col_widths"
export const DEFAULT_COL_WIDTHS: Record<ResizableColKey, number> = {
  type: 130,
  name: 340,
  status: 118,
}

export function readStoredColWidths(): Record<ResizableColKey, number> {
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

export function persistColWidths(widths: Record<ResizableColKey, number>) {
  try {
    window.localStorage.setItem(STORAGE_KEY_COL_WIDTHS, JSON.stringify(widths))
  } catch {
    // 忽略本地存储异常
  }
}

interface BuildComponentColumnsOptions {
  colWidths: Record<ResizableColKey, number>
  onResizeWidth: (key: ResizableColKey, width: number) => void
  onResizeEnd: (key: ResizableColKey, width: number) => void
  onResetWidth: (key: ResizableColKey) => void
  onCopyLink: (link: string) => void
  onSelect: (key: string) => void
}

/** 构建组件状态表格列定义（支持表头拖拽调宽与摘要渲染）。 */
export function buildComponentColumns({
  colWidths,
  onResizeWidth,
  onResizeEnd,
  onResetWidth,
  onCopyLink,
  onSelect,
}: BuildComponentColumnsOptions): ColumnsType<ComponentItem> {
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
          onResizeWidth: (w) => onResizeWidth("type", w),
          onResizeEnd: (w) => onResizeEnd("type", w),
          onResetWidth: () => onResetWidth("type"),
        }) as ResizableHeaderCellProps,
      render: (type: string) => {
        const meta = getTypeMeta(type)
        return (
          <Tag color={meta.color} className="!m-0">
            {meta.label}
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
          onResizeWidth: (w) => onResizeWidth("name", w),
          onResizeEnd: (w) => onResizeEnd("name", w),
          onResetWidth: () => onResetWidth("name"),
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
          onResizeWidth: (w) => onResizeWidth("status", w),
          onResizeEnd: (w) => onResizeEnd("status", w),
          onResetWidth: () => onResetWidth("status"),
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
            <div className="flex flex-col gap-1 text-xs">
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
}

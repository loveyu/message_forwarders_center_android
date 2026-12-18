import { useMemo, useRef, useState } from "react"
import { Button, Card, Table, Typography } from "antd"
import { ColumnWidthOutlined } from "@ant-design/icons"
import type { ComponentItem } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { getComponentKey } from "./componentHelpers"
import {
  buildComponentColumns,
  DEFAULT_COL_WIDTHS,
  persistColWidths,
  readStoredColWidths,
  type ResizableColKey,
} from "./componentTableColumns"
import { ResizableHeaderCell } from "./ResizableHeaderCell"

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
  const colWidthsRef = useRef(colWidths)
  colWidthsRef.current = colWidths

  const isCustomColWidth =
    colWidths.type !== DEFAULT_COL_WIDTHS.type ||
    colWidths.name !== DEFAULT_COL_WIDTHS.name ||
    colWidths.status !== DEFAULT_COL_WIDTHS.status

  const columns = useMemo(
    () =>
      buildComponentColumns({
        colWidths,
        onResizeWidth: (key, width) =>
          setColWidths((prev) => (prev[key] === width ? prev : { ...prev, [key]: width })),
        onResizeEnd: (key, width) => {
          const next = { ...colWidthsRef.current, [key]: width }
          colWidthsRef.current = next
          persistColWidths(next)
        },
        onResetWidth: (key) => {
          setColWidths((prev) => {
            const next = { ...prev, [key]: DEFAULT_COL_WIDTHS[key] }
            persistColWidths(next)
            return next
          })
        },
        onCopyLink,
        onSelect,
      }),
    [colWidths, onCopyLink, onSelect],
  )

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
            onClick={() => {
              const reset = { ...DEFAULT_COL_WIDTHS }
              setColWidths(reset)
              persistColWidths(reset)
            }}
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
          pageSize: 30,
          showSizeChanger: !isMobile,
          simple: isMobile,
          showTotal: isMobile ? undefined : (t) => `共 ${t} 个组件`,
          className: "!px-3 !mb-2",
        }}
        rowClassName={(record) => {
          const isActive = activeKey === getComponentKey(record)
          const hasErr = Boolean(record.error)
          return [
            "cursor-pointer transition-colors",
            isActive ? "bg-blue-500/8 dark:bg-blue-500/15" : "",
            hasErr && !isActive ? "bg-red-500/[0.03]" : "",
          ].join(" ")
        }}
        onRow={(record) => ({
          onClick: () => onSelect(getComponentKey(record)),
        })}
        columns={columns}
      />
    </Card>
  )
}

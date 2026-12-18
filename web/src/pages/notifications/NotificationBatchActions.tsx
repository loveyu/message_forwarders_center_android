import { Button, Popconfirm, Space, Typography } from "antd"
import { ClearOutlined, DeleteOutlined, ReloadOutlined } from "@ant-design/icons"

interface NotificationBatchActionsProps {
  entityLabel: string
  matched: number
  total: number
  hasFilters: boolean
  selectedCount: number
  deletingSelected: boolean
  clearingFiltered: boolean
  clearDisabled?: boolean
  refreshing: boolean
  onDeleteSelected: () => void
  onClearFiltered: () => void
  onRefresh: () => void
}

/**
 * 两组通知列表共用的批量操作与刷新工具条。
 */
export function NotificationBatchActions({
  entityLabel,
  matched,
  total,
  hasFilters,
  selectedCount,
  deletingSelected,
  clearingFiltered,
  clearDisabled = false,
  refreshing,
  onDeleteSelected,
  onClearFiltered,
  onRefresh,
}: NotificationBatchActionsProps) {
  const isClearDisabled = matched === 0 || clearDisabled || deletingSelected || clearingFiltered
  return (
    <Space wrap size={8}>
      <Typography.Text type="secondary" className="text-xs">
        匹配 {matched} / 共 {total} 条
      </Typography.Text>
      {selectedCount > 0 && (
        <Popconfirm
          title={`确认删除选中的 ${selectedCount} 条${entityLabel}？`}
          onConfirm={onDeleteSelected}
        >
          <Button
            size="small"
            danger
            icon={<DeleteOutlined />}
            loading={deletingSelected}
          >
            删除所选 ({selectedCount})
          </Button>
        </Popconfirm>
      )}
      <Popconfirm
        title={
          hasFilters
            ? `确认清空当前筛选匹配的 ${matched} 条${entityLabel}？`
            : `确认清空全部 ${total} 条${entityLabel}？此操作不可恢复`
        }
        onConfirm={onClearFiltered}
        disabled={isClearDisabled}
      >
        <Button
          size="small"
          danger
          icon={<ClearOutlined />}
          disabled={isClearDisabled}
          loading={clearingFiltered}
        >
          {hasFilters ? "清空筛选结果" : "清空全部"}
        </Button>
      </Popconfirm>
      <Button size="small" icon={<ReloadOutlined />} loading={refreshing} onClick={onRefresh}>
        刷新
      </Button>
    </Space>
  )
}

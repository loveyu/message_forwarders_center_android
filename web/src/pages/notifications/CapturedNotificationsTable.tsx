import { Button, Card, Popconfirm, Space, Table, Tag, Tooltip } from "antd"
import type { ColumnsType } from "antd/es/table"
import { CodeOutlined, CopyOutlined, DeleteOutlined, EyeOutlined } from "@ant-design/icons"
import type { CapturedNotificationItem, CapturedNotificationStatus } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import {
  formatDateTime,
  formatRelativeTime,
  getCapturedStatusMeta,
} from "./notificationHelpers"

interface CapturedNotificationsTableProps {
  items: CapturedNotificationItem[]
  loading: boolean
  hasFilters: boolean
  page: number
  pageSize: number
  total: number
  selectedIds: number[]
  onSelectIds: (ids: number[]) => void
  onPageChange: (page: number, pageSize: number) => void
  onSelectRecord: (record: CapturedNotificationItem) => void
  onCopyText: (record: CapturedNotificationItem) => void
  onCopyJson: (record: CapturedNotificationItem) => void
  onFilterByApp: (packageName: string) => void
  onToggleStatus: (status: CapturedNotificationStatus) => void
  onDeleteOne: (id: number) => void
}

export function CapturedNotificationsTable({
  items,
  loading,
  hasFilters,
  page,
  pageSize,
  total,
  selectedIds,
  onSelectIds,
  onPageChange,
  onSelectRecord,
  onCopyText,
  onCopyJson,
  onFilterByApp,
  onToggleStatus,
  onDeleteOne,
}: CapturedNotificationsTableProps) {
  const isMobile = useIsMobile()
  const columns: ColumnsType<CapturedNotificationItem> = [
    {
      title: "时间",
      dataIndex: "postTime",
      width: 155,
      render: (ts: number) => (
        <Tooltip title={formatDateTime(ts)}>
          <div className="mono text-xs">{formatDateTime(ts).slice(5)}</div>
          <div className="text-[11px] opacity-55">{formatRelativeTime(ts)}</div>
        </Tooltip>
      ),
    },
    {
      title: "来源应用",
      dataIndex: "appName",
      width: 185,
      render: (_, r) => (
        <div
          className="cursor-pointer flex flex-col gap-0.5"
          onClick={(e) => {
            e.stopPropagation()
            onFilterByApp(r.packageName)
          }}
        >
          <div className="truncate font-medium text-blue-600 hover:underline dark:text-blue-400">
            {r.appName || r.packageName}
          </div>
          <div className="mono truncate text-[11px] opacity-60">{r.packageName}</div>
        </div>
      ),
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 90,
      render: (status: string) => {
        const meta = getCapturedStatusMeta(status)
        return (
          <Tag
            color={meta.tagColor}
            className="!m-0 cursor-pointer"
            onClick={(e) => {
              e.stopPropagation()
              onToggleStatus(status as CapturedNotificationStatus)
            }}
          >
            {meta.label}
          </Tag>
        )
      },
    },
    {
      title: "标题 / 内容",
      dataIndex: "title",
      render: (_, r) => (
        <div className="min-w-0 flex flex-col gap-0.5">
          <div className="truncate font-medium">{r.title || "(无标题)"}</div>
          <div className="line-clamp-2 text-xs text-black/65 dark:text-white/65">
            {r.content || "-"}
          </div>
        </div>
      ),
    },
    {
      title: "操作",
      key: "actions",
      width: 145,
      render: (_, r) => (
        <Space size={2} onClick={(e) => e.stopPropagation()}>
          <Tooltip title="查看详情">
            <Button
              type="text"
              size="small"
              icon={<EyeOutlined />}
              onClick={() => onSelectRecord(r)}
            />
          </Tooltip>
          <Tooltip title="复制文本">
            <Button
              type="text"
              size="small"
              icon={<CopyOutlined />}
              onClick={() => onCopyText(r)}
            />
          </Tooltip>
          <Tooltip title="复制 JSON">
            <Button
              type="text"
              size="small"
              icon={<CodeOutlined />}
              onClick={() => onCopyJson(r)}
            />
          </Tooltip>
          <Popconfirm title="确认删除此捕获记录？" onConfirm={() => onDeleteOne(r.id)}>
            <Button type="text" size="small" danger icon={<DeleteOutlined />} />
          </Popconfirm>
        </Space>
      ),
    },
  ]

  return (
    <Card size="small" styles={{ body: { padding: 0 } }}>
      <Table<CapturedNotificationItem>
        size="small"
        rowKey="id"
        columns={columns}
        dataSource={items}
        loading={loading}
        scroll={{ x: 760 }}
        rowSelection={{
          selectedRowKeys: selectedIds,
          onChange: (keys) => onSelectIds(keys.map(Number)),
        }}
        onRow={(record) => ({
          onClick: () => onSelectRecord(record),
          className: "cursor-pointer",
        })}
        locale={{ emptyText: hasFilters ? "没有符合条件的捕获通知" : "暂无捕获通知记录" }}
        pagination={{
          current: page,
          pageSize,
          total,
          showSizeChanger: !isMobile,
          pageSizeOptions: ["20", "50", "100"],
          showTotal: isMobile ? undefined : (t) => `共 ${t} 条`,
          onChange: onPageChange,
          className: "!px-3 !mb-2",
        }}
      />
    </Card>
  )
}

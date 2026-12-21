import { Button, Card, Popconfirm, Space, Table, Tag, Tooltip } from "antd"
import type { ColumnsType } from "antd/es/table"
import { CopyOutlined, DeleteOutlined, EyeOutlined, LinkOutlined } from "@ant-design/icons"
import type { NotifyHistoryItem } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { extractUrls, formatDateTime, formatRelativeTime } from "./notificationHelpers"

interface NotifyHistoryTableProps {
  items: NotifyHistoryItem[]
  loading: boolean
  hasFilters: boolean
  page: number
  pageSize: number
  total: number
  selectedIds: number[]
  onSelectIds: (ids: number[]) => void
  onPageChange: (page: number, pageSize: number) => void
  onSelectRecord: (record: NotifyHistoryItem) => void
  onCopyContent: (record: NotifyHistoryItem) => void
  onFilterByOutput: (outputName: string) => void
  onFilterByRule: (rule: string) => void
  onDeleteOne: (id: number) => void
}

export function NotifyHistoryTable({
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
  onCopyContent,
  onFilterByOutput,
  onFilterByRule,
  onDeleteOne,
}: NotifyHistoryTableProps) {
  const isMobile = useIsMobile()
  const columns: ColumnsType<NotifyHistoryItem> = [
    {
      title: "时间",
      dataIndex: "createdAt",
      width: 155,
      render: (ts: number) => (
        <Tooltip title={formatDateTime(ts)}>
          <div className="mono text-xs">{formatDateTime(ts).slice(5)}</div>
          <div className="text-[11px] opacity-55">{formatRelativeTime(ts)}</div>
        </Tooltip>
      ),
    },
    {
      title: "标题 / 内容",
      dataIndex: "title",
      render: (_, r) => {
        const urlCount = extractUrls(r.content).length
        return (
          <div className="min-w-0 flex flex-col gap-0.5">
            <div className="flex items-center gap-1.5">
              <span className="truncate font-medium">{r.title || "(无标题)"}</span>
              {urlCount > 0 && (
                <Tag color="cyan" className="!m-0 shrink-0 !px-1 !text-[11px]">
                  <LinkOutlined /> {urlCount}
                </Tag>
              )}
              {r.popup && (
                <Tag color="orange" className="!m-0 shrink-0 !px-1 !text-[11px]">
                  弹窗
                </Tag>
              )}
              {r.persistent && (
                <Tag color="purple" className="!m-0 shrink-0 !px-1 !text-[11px]">
                  常驻
                </Tag>
              )}
            </div>
            <div className="line-clamp-2 text-xs text-black/65 dark:text-white/65">
              {r.content || "-"}
            </div>
          </div>
        )
      },
    },
    {
      title: "输出 / 渠道",
      dataIndex: "outputName",
      width: 170,
      render: (_, r) => (
        <div className="flex flex-col gap-1">
          <Tag
            color="blue"
            className="self-start !m-0 cursor-pointer"
            onClick={(e) => {
              e.stopPropagation()
              onFilterByOutput(r.outputName)
            }}
          >
            {r.outputName}
          </Tag>
          <div className="mono truncate text-[11px] opacity-60">{r.channel}</div>
        </div>
      ),
    },
    {
      title: "来源规则 / 输入",
      dataIndex: "sourceRule",
      width: 170,
      render: (_, r) => (
        <div className="flex flex-col gap-1">
          {r.sourceRule ? (
            <Tag
              className="self-start !m-0 cursor-pointer"
              onClick={(e) => {
                e.stopPropagation()
                onFilterByRule(r.sourceRule!)
              }}
            >
              {r.sourceRule}
            </Tag>
          ) : (
            <span className="text-xs opacity-45">-</span>
          )}
          {r.sourceInput && (
            <div className="mono truncate text-[11px] opacity-60">{r.sourceInput}</div>
          )}
        </div>
      ),
    },
    {
      title: "操作",
      key: "actions",
      width: 120,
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
          <Tooltip title="复制内容">
            <Button
              type="text"
              size="small"
              icon={<CopyOutlined />}
              onClick={() => onCopyContent(r)}
            />
          </Tooltip>
          <Popconfirm title="确认删除此通知记录？" onConfirm={() => onDeleteOne(r.id)}>
            <Button type="text" size="small" danger icon={<DeleteOutlined />} />
          </Popconfirm>
        </Space>
      ),
    },
  ]

  return (
    <Card size="small" styles={{ body: { padding: 0 } }}>
      <Table<NotifyHistoryItem>
        size="small"
        rowKey="id"
        columns={columns}
        dataSource={items}
        loading={loading}
        scroll={{ x: 820 }}
        rowSelection={{
          selectedRowKeys: selectedIds,
          onChange: (keys) => onSelectIds(keys.map(Number)),
        }}
        onRow={(record) => ({
          onClick: () => onSelectRecord(record),
          className: "cursor-pointer",
        })}
        locale={{ emptyText: hasFilters ? "没有符合条件的推送通知记录" : "暂无推送通知记录" }}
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

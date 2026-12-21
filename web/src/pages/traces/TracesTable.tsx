import { Button, Card, Space, Table, Tag, Tooltip, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { ApartmentOutlined, EyeOutlined } from "@ant-design/icons"
import type { RuleTraceListItem } from "@/core/api/types"
import { formatBytes, formatTraceTime, getTraceStatusMeta } from "./traceHelpers"

interface TracesTableProps {
  items: RuleTraceListItem[]
  loading: boolean
  page: number
  pageSize: number
  total: number
  selectedRowKeys: React.Key[]
  onSelectChange: (keys: React.Key[]) => void
  onPageChange: (page: number) => void
  onOpenDetail: (traceId: string) => void
  onOpenFlow: (traceId: string) => void
}

/** 优先展示 summary 中实际触发输出/报错的规则，避免多规则命中时拉高行高。 */
function pickPrimaryRule(row: RuleTraceListItem): { primary: string | null; rest: string[] } {
  if (row.ruleNames.length === 0) return { primary: null, rest: [] }
  const summaryRule = row.summary.split(" -> ")[0]?.trim()
  const primary =
    summaryRule && row.ruleNames.includes(summaryRule) ? summaryRule : row.ruleNames[0]
  return {
    primary,
    rest: row.ruleNames.filter((r) => r !== primary),
  }
}

export function TracesTable({
  items,
  loading,
  page,
  pageSize,
  total,
  selectedRowKeys,
  onSelectChange,
  onPageChange,
  onOpenDetail,
  onOpenFlow,
}: TracesTableProps) {
  const columns: ColumnsType<RuleTraceListItem> = [
    {
      title: "时间",
      dataIndex: "createdAt",
      width: 142,
      render: (ms: number, row) => (
        <div className="mono text-xs leading-snug">
          <div>{formatTraceTime(ms).slice(0, 14)}</div>
          <div className="text-[11px] opacity-55">
            #{row.traceId.slice(0, 8)} · {row.elapsedMs}ms
          </div>
        </div>
      ),
    },
    {
      title: "状态",
      dataIndex: "status",
      width: 92,
      render: (status: string) => {
        const meta = getTraceStatusMeta(status)
        return (
          <Tag color={meta.color} className="!m-0">
            {meta.label}
          </Tag>
        )
      },
    },
    {
      title: "Input 源",
      dataIndex: "source",
      width: 138,
      ellipsis: true,
      render: (src: string, row) => (
        <div className="mono min-w-0 text-xs leading-snug">
          <div className="truncate font-medium" title={src}>
            {src}
          </div>
          <div className="text-[11px] opacity-55">{formatBytes(row.inputSize)}</div>
        </div>
      ),
    },
    {
      title: "规则 / 输出",
      key: "chain",
      width: 230,
      render: (_, row) => {
        const { primary, rest } = pickPrimaryRule(row)
        const primaryOut = row.outputNames[0] ?? null
        const restOuts = row.outputNames.slice(1)
        return (
          <div className="mono flex flex-col gap-1 text-xs leading-tight">
            <div className="flex items-center gap-1">
              {primary ? (
                <Tooltip title={row.ruleNames.join(", ")}>
                  <Tag color="gold" className="!m-0 max-w-[175px] truncate text-[11px]">
                    {primary}
                  </Tag>
                </Tooltip>
              ) : (
                <Typography.Text type="secondary" className="text-xs">
                  -
                </Typography.Text>
              )}
              {rest.length > 0 && (
                <Tooltip title={`其余命中规则：${rest.join(", ")}`}>
                  <Tag className="!m-0 px-1 text-[10px] opacity-75">+{rest.length}</Tag>
                </Tooltip>
              )}
            </div>
            {primaryOut && (
              <div className="flex items-center gap-1 text-[11px] text-emerald-700 dark:text-emerald-400">
                <span className="truncate" title={row.outputNames.join(", ")}>
                  → {primaryOut}
                </span>
                {restOuts.length > 0 && (
                  <Tooltip title={`其余输出：${restOuts.join(", ")}`}>
                    <span className="shrink-0 opacity-70">+{restOuts.length}</span>
                  </Tooltip>
                )}
              </div>
            )}
          </div>
        )
      },
    },
    {
      title: "结果摘要 & 输入预览",
      dataIndex: "summary",
      ellipsis: true,
      render: (summary: string, row) => (
        <div className="mono min-w-0 flex flex-col gap-0.5 text-xs leading-snug">
          <div className="truncate font-medium" title={summary}>
            {summary || "-"}
          </div>
          {row.inputPreview && (
            <div className="truncate text-[11px] opacity-55" title={row.inputPreview}>
              {row.inputPreview}
            </div>
          )}
        </div>
      ),
    },
    {
      title: "操作",
      key: "actions",
      width: 82,
      align: "center",
      render: (_, row) => (
        <Space size={2} onClick={(e) => e.stopPropagation()}>
          <Tooltip title="查看调用链详情">
            <Button
              type="text"
              size="small"
              icon={<EyeOutlined />}
              onClick={() => onOpenDetail(row.traceId)}
            />
          </Tooltip>
          <Tooltip title="在组件流程图中高亮此调用链">
            <Button
              type="text"
              size="small"
              icon={<ApartmentOutlined />}
              onClick={() => onOpenFlow(row.traceId)}
            />
          </Tooltip>
        </Space>
      ),
    },
  ]

  return (
    <Card size="small" styles={{ body: { padding: 0 } }}>
      <Table<RuleTraceListItem>
        size="small"
        rowKey="id"
        columns={columns}
        dataSource={items}
        loading={loading}
        scroll={{ x: 760 }}
        rowClassName={() => "cursor-pointer"}
        rowSelection={{
          selectedRowKeys,
          onChange: onSelectChange,
        }}
        onRow={(record) => ({
          onClick: () => onOpenDetail(record.traceId),
        })}
        pagination={{
          current: page,
          pageSize,
          total,
          showSizeChanger: false,
          showTotal: (t) => `共 ${t} 条`,
          onChange: onPageChange,
          className: "!px-3 !mb-2",
        }}
      />
    </Card>
  )
}

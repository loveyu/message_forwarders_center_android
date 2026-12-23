import { Button, Card, Empty, Input, Select, Space, Switch, Tag, Typography } from "antd"
import { FileTextOutlined, ReloadOutlined } from "@ant-design/icons"
import type { LogFileItem } from "@/core/api/types"
import { formatLogBytes, formatLogTime } from "./logFormatters"

export function LogFileListCard({
  files,
  totalCount,
  totalSizeBytes,
  groups,
  selectedGroup,
  onGroupChange,
  hideEmpty,
  onHideEmptyChange,
  hiddenEmptyCount,
  filter,
  onFilterChange,
  selectedId,
  onSelect,
  loading,
  onRefresh,
}: {
  files: LogFileItem[]
  totalCount: number
  totalSizeBytes: number
  groups: Array<{ value: string; label: string }>
  selectedGroup: string
  onGroupChange: (v: string) => void
  hideEmpty: boolean
  onHideEmptyChange: (v: boolean) => void
  hiddenEmptyCount: number
  filter: string
  onFilterChange: (v: string) => void
  selectedId: string | null
  onSelect: (id: string) => void
  loading: boolean
  onRefresh: () => void
}) {
  return (
    <Card
      size="small"
      className="logs-fill-card"
      title={`日志文件 (${files.length}/${totalCount} · ${formatLogBytes(totalSizeBytes)})`}
      extra={
        <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={onRefresh}>
          刷新
        </Button>
      }
    >
      <div className="mb-2 flex shrink-0 flex-col gap-1.5">
        <div className="flex items-center gap-1.5">
          <Select
            size="small"
            aria-label="日志分组筛选"
            value={selectedGroup}
            onChange={onGroupChange}
            options={groups}
            className="min-w-0 flex-1"
          />
          <Space size={4} className="shrink-0">
            <Switch
              size="small"
              aria-label="隐藏空文件"
              checked={hideEmpty}
              onChange={onHideEmptyChange}
            />
            <Typography.Text type="secondary" className="text-[11px]">
              隐藏空文件{hiddenEmptyCount > 0 ? `(${hiddenEmptyCount})` : ""}
            </Typography.Text>
          </Space>
        </div>
        <Input
          size="small"
          allowClear
          placeholder="筛选文件名 / 路径 / 分组"
          value={filter}
          onChange={(e) => onFilterChange(e.target.value)}
        />
      </div>
      <div className="max-h-56 flex flex-col gap-1.5 overflow-auto pr-1 md:max-h-none md:min-h-0 md:flex-1">
        {files.length === 0 ? (
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无匹配的日志文件" />
        ) : (
          files.map((f) => {
            const active = f.id === selectedId
            const hasSubPath = f.relativePath && f.relativePath !== f.name
            return (
              <div
                key={f.id}
                onClick={() => onSelect(f.id)}
                title={f.relativePath || f.name}
                className={`shrink-0 cursor-pointer rounded border p-2 text-xs transition ${
                  active
                    ? "border-blue-500 bg-blue-500/10"
                    : "border-black/10 hover:bg-black/[0.03] dark:border-white/10 dark:hover:bg-white/[0.04]"
                }`}
              >
                <div className="flex items-center justify-between gap-1">
                  <span className="truncate font-medium">
                    <FileTextOutlined className="mr-1 opacity-60" />
                    {hasSubPath ? f.relativePath : f.name}
                  </span>
                  {f.isActive && (
                    <Tag color="processing" className="!mr-0 shrink-0">
                      写入中
                    </Tag>
                  )}
                </div>
                <div className="mt-1 flex flex-wrap items-center justify-between gap-1 opacity-70">
                  <Tag className="!mr-0 !text-[10px] !leading-4">{f.groupLabel}</Tag>
                  <span>{formatLogBytes(f.sizeBytes)}</span>
                </div>
                <div className="mt-0.5 text-[11px] opacity-50">{formatLogTime(f.lastModifiedMs)}</div>
              </div>
            )
          })
        )}
      </div>
    </Card>
  )
}

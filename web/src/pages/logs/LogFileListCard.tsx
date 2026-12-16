import { Button, Card, Empty, Input, Tag } from "antd"
import { FileTextOutlined, ReloadOutlined } from "@ant-design/icons"
import type { LogFileItem } from "@/core/api/types"

export function formatLogBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

function formatTime(ms: number): string {
  if (!ms) return "-"
  return new Date(ms).toLocaleString("zh-CN", { hour12: false })
}

export function LogFileListCard({
  files,
  totalCount,
  totalSizeBytes,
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
      title={`日志文件 (${totalCount} 个 · ${formatLogBytes(totalSizeBytes)})`}
      extra={
        <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={onRefresh}>
          刷新
        </Button>
      }
    >
      <Input
        size="small"
        allowClear
        placeholder="筛选文件名 / 分组"
        value={filter}
        onChange={(e) => onFilterChange(e.target.value)}
        className="mb-2"
      />
      <div className="h-[calc(100vh-300px)] min-h-80 space-y-1.5 overflow-auto pr-1">
        {files.length === 0 ? (
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无日志文件" />
        ) : (
          files.map((f) => {
            const active = f.id === selectedId
            return (
              <div
                key={f.id}
                onClick={() => onSelect(f.id)}
                className={`cursor-pointer rounded border p-2 text-xs transition ${
                  active
                    ? "border-blue-500 bg-blue-500/10"
                    : "border-black/10 hover:bg-black/[0.03] dark:border-white/10 dark:hover:bg-white/[0.04]"
                }`}
              >
                <div className="flex items-center justify-between gap-1">
                  <span className="truncate font-medium">
                    <FileTextOutlined className="mr-1 opacity-60" />
                    {f.name}
                  </span>
                  {f.isActive && <Tag color="processing">写入中</Tag>}
                </div>
                <div className="mt-1 flex flex-wrap items-center justify-between gap-1 opacity-70">
                  <Tag className="!mr-0 !text-[10px] !leading-4">{f.groupLabel}</Tag>
                  <span>{formatLogBytes(f.sizeBytes)}</span>
                </div>
                <div className="mt-0.5 text-[11px] opacity-50">{formatTime(f.lastModifiedMs)}</div>
              </div>
            )
          })
        )}
      </div>
    </Card>
  )
}

import type { RefObject } from "react"
import { Button, Card, Popconfirm, Space, Tooltip, Typography } from "antd"
import {
  ArrowDownOutlined,
  ArrowUpOutlined,
  ClearOutlined,
  DeleteOutlined,
  MenuUnfoldOutlined,
  ReloadOutlined,
} from "@ant-design/icons"
import type { LogFileItem } from "@/core/api/types"
import { formatLogBytes } from "./logFormatters"

interface LogFileViewerCardProps {
  selectedFile?: LogFileItem
  selectedId: string | null
  content: string
  contentTrimmed: boolean
  fileSize: number
  startOffset: number
  endOffset: number
  hasMoreBefore: boolean
  hasMoreAfter: boolean
  chunkLoading: boolean
  clearing: boolean
  deleting: boolean
  wordWrap: boolean
  viewerRef: RefObject<HTMLDivElement | null>
  onToggleWordWrap: () => void
  onLoadEarlier: () => void
  onLoadNewer: () => void
  onReloadTail: (id: string) => void
  onClearFile: (id: string) => void
  onDeleteFile: (id: string) => void
  onScroll: () => void
}

/** 日志文件右侧内容预览卡片：标题展示路径与区间，操作工具条与分块滚动预览区独立分层。 */
export function LogFileViewerCard({
  selectedFile,
  selectedId,
  content,
  contentTrimmed,
  fileSize,
  startOffset,
  endOffset,
  hasMoreBefore,
  hasMoreAfter,
  chunkLoading,
  clearing,
  deleting,
  wordWrap,
  viewerRef,
  onToggleWordWrap,
  onLoadEarlier,
  onLoadNewer,
  onReloadTail,
  onClearFile,
  onDeleteFile,
  onScroll,
}: LogFileViewerCardProps) {
  const displayPath = selectedFile
    ? selectedFile.relativePath && selectedFile.relativePath !== selectedFile.name
      ? selectedFile.relativePath
      : selectedFile.name
    : ""

  return (
    <Card
      size="small"
      className="logs-fill-card"
      title={
        selectedFile ? (
          <div className="flex min-w-0 items-center justify-between gap-2">
            <span className="truncate" title={displayPath}>
              {displayPath}
            </span>
            <Typography.Text type="secondary" className="shrink-0 text-xs font-normal tabular-nums">
              {formatLogBytes(startOffset)} ~ {formatLogBytes(endOffset)} / {formatLogBytes(fileSize)}
            </Typography.Text>
          </div>
        ) : (
          "请选择左侧日志文件"
        )
      }
    >
      {selectedFile && (
        <div className="mb-2 flex shrink-0 flex-wrap items-center justify-between gap-1.5">
          <Space wrap size={6}>
            <Button
              size="small"
              type={wordWrap ? "primary" : "default"}
              ghost={wordWrap}
              icon={<MenuUnfoldOutlined />}
              onClick={onToggleWordWrap}
            >
              强制换行
            </Button>
            <Button
              size="small"
              icon={<ArrowUpOutlined />}
              disabled={!hasMoreBefore}
              loading={chunkLoading}
              onClick={onLoadEarlier}
            >
              更早
            </Button>
            <Button
              size="small"
              icon={<ArrowDownOutlined />}
              loading={chunkLoading}
              onClick={onLoadNewer}
            >
              {hasMoreAfter ? "加载更多" : "追尾刷新"}
            </Button>
            <Button
              size="small"
              icon={<ReloadOutlined />}
              loading={chunkLoading}
              onClick={() => onReloadTail(selectedFile.id)}
            >
              重载末尾
            </Button>
          </Space>
          <Space size={6}>
            <Popconfirm
              title="确认清空此日志文件内容？"
              onConfirm={() => onClearFile(selectedFile.id)}
            >
              <Button size="small" icon={<ClearOutlined />} loading={clearing}>
                清空
              </Button>
            </Popconfirm>
            {selectedFile.isActive &&
            selectedFile.group !== "app_logs" &&
            selectedFile.group !== "syncthing_logs" ? (
              <Tooltip title="运行中进程正在写入此文件，请改用「清空」">
                <Button size="small" danger icon={<DeleteOutlined />} disabled>
                  删除
                </Button>
              </Tooltip>
            ) : (
              <Popconfirm
                title="确认删除此日志文件？不可恢复"
                onConfirm={() => onDeleteFile(selectedFile.id)}
              >
                <Button size="small" danger icon={<DeleteOutlined />} loading={deleting}>
                  删除
                </Button>
              </Popconfirm>
            )}
          </Space>
        </div>
      )}

      <div
        ref={viewerRef}
        onScroll={onScroll}
        className="mono h-[55vh] min-h-72 overflow-auto rounded border border-black/10 bg-black/[0.02] p-2.5 text-xs leading-5 md:h-auto md:min-h-0 md:flex-1 dark:border-white/10 dark:bg-white/[0.02]"
      >
        {!selectedId ? (
          <div className="py-12 text-center opacity-50">请从左侧选择要查看的日志文件</div>
        ) : content.length === 0 ? (
          <div className="py-12 text-center opacity-50">
            {chunkLoading ? "正在读取..." : "文件内容为空"}
          </div>
        ) : (
          <>
            {hasMoreBefore && (
              <div className="mb-2 text-center">
                <Button size="small" type="link" disabled={chunkLoading} onClick={onLoadEarlier}>
                  {contentTrimmed
                    ? "已达 512 KB 上限，点击手动加载更早日志..."
                    : "滚动到顶部或点击加载更早日志..."}
                </Button>
              </div>
            )}
            {contentTrimmed && (
              <div className="mb-2 text-center text-[11px] opacity-60">
                已达到单页显示上限 (512 KB)，超出部分已自动裁剪，可点击「重载末尾」恢复最新内容
              </div>
            )}
            <pre className={`m-0 ${wordWrap ? "break-all whitespace-pre-wrap" : "whitespace-pre"}`}>
              {content}
            </pre>
          </>
        )}
      </div>
    </Card>
  )
}

import type { RefObject } from "react"
import { Button, Card, Popconfirm, Space, Typography } from "antd"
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

/** 日志文件右侧内容预览卡片：操作工具条与分块滚动预览区。 */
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
  return (
    <Card
      size="small"
      title={
        selectedFile ? (
          <Space size={6} wrap>
            <span>{selectedFile.name}</span>
            <Typography.Text type="secondary" className="text-xs font-normal">
              {formatLogBytes(startOffset)} ~ {formatLogBytes(endOffset)} / {formatLogBytes(fileSize)}
            </Typography.Text>
          </Space>
        ) : (
          "请选择左侧日志文件"
        )
      }
      extra={
        selectedFile && (
          <Space wrap size="small">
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
            <Popconfirm
              title="确认清空此日志文件内容？"
              onConfirm={() => onClearFile(selectedFile.id)}
            >
              <Button size="small" icon={<ClearOutlined />} loading={clearing}>
                清空
              </Button>
            </Popconfirm>
            <Popconfirm
              title="确认删除此日志文件？不可恢复"
              onConfirm={() => onDeleteFile(selectedFile.id)}
            >
              <Button size="small" danger icon={<DeleteOutlined />} loading={deleting}>
                删除
              </Button>
            </Popconfirm>
          </Space>
        )
      }
    >
      <div
        ref={viewerRef}
        onScroll={onScroll}
        className="mono h-[55vh] min-h-72 overflow-auto rounded border border-black/10 bg-black/[0.02] p-2.5 text-xs leading-5 md:h-[calc(100vh-300px)] md:min-h-80 dark:border-white/10 dark:bg-white/[0.02]"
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

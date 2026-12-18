import { useCallback, useEffect, useMemo, useRef, useState } from "react"
import { App as AntdApp, Button, Card, Col, Popconfirm, Row, Space, Typography } from "antd"
import {
  ArrowDownOutlined,
  ArrowUpOutlined,
  ClearOutlined,
  DeleteOutlined,
  MenuUnfoldOutlined,
  ReloadOutlined,
} from "@ant-design/icons"
import { useMutation, useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { LogFileItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { LogFileListCard } from "./LogFileListCard"
import { formatLogBytes } from "./logFormatters"

const CHUNK_LIMIT = 32 * 1024
const MAX_VIEWER_CHARS = 512 * 1024

export function LogFilesPanel() {
  const { message } = AntdApp.useApp()
  const token = useAppStore((s) => s.token)

  const [fileFilter, setFileFilter] = useState("")
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [content, setContent] = useState("")
  const [fileSize, setFileSize] = useState(0)
  const [startOffset, setStartOffset] = useState(0)
  const [endOffset, setEndOffset] = useState(0)
  const [hasMoreBefore, setHasMoreBefore] = useState(false)
  const [hasMoreAfter, setHasMoreAfter] = useState(false)
  const [chunkLoading, setChunkLoading] = useState(false)
  const [wordWrap, setWordWrap] = useState(true)

  const viewerRef = useRef<HTMLDivElement | null>(null)
  const loadingMoreRef = useRef(false)
  const requestEpochRef = useRef(0)
  const [contentTrimmed, setContentTrimmed] = useState(false)

  const listQuery = useQuery({
    queryKey: ["log-files"],
    queryFn: () => debugApi.getLogFiles(),
    enabled: Boolean(token),
  })

  const filteredFiles = useMemo(() => {
    const all = listQuery.data?.files ?? []
    const q = fileFilter.trim().toLowerCase()
    if (!q) return all
    return all.filter(
      (f) =>
        f.name.toLowerCase().includes(q) ||
        f.relativePath.toLowerCase().includes(q) ||
        f.groupLabel.toLowerCase().includes(q),
    )
  }, [listQuery.data, fileFilter])

  const selectedFile: LogFileItem | undefined = useMemo(
    () => listQuery.data?.files.find((f) => f.id === selectedId),
    [listQuery.data, selectedId],
  )

  const loadTail = useCallback(
    async (id: string) => {
      const epoch = ++requestEpochRef.current
      loadingMoreRef.current = false
      setChunkLoading(true)
      setContentTrimmed(false)
      try {
        const res = await debugApi.getLogFileContent({ id, direction: "tail", limit: CHUNK_LIMIT })
        if (requestEpochRef.current !== epoch) return
        setContent(res.content)
        setFileSize(res.fileSize)
        setStartOffset(res.startOffset)
        setEndOffset(res.endOffset)
        setHasMoreBefore(res.hasMoreBefore)
        setHasMoreAfter(res.hasMoreAfter)
        window.requestAnimationFrame(() => {
          if (requestEpochRef.current === epoch && viewerRef.current) {
            viewerRef.current.scrollTop = viewerRef.current.scrollHeight
          }
        })
      } catch (err) {
        if (requestEpochRef.current === epoch) {
          message.error(err instanceof Error ? err.message : "读取日志文件失败")
        }
      } finally {
        if (requestEpochRef.current === epoch) {
          setChunkLoading(false)
        }
      }
    },
    [message],
  )

  useEffect(() => {
    if (!selectedId && filteredFiles.length > 0) setSelectedId(filteredFiles[0].id)
  }, [selectedId, filteredFiles])

  useEffect(() => {
    if (selectedId) {
      void loadTail(selectedId)
    } else {
      requestEpochRef.current += 1
      loadingMoreRef.current = false
      setContent("")
      setContentTrimmed(false)
      setFileSize(0)
      setStartOffset(0)
      setEndOffset(0)
      setHasMoreBefore(false)
      setHasMoreAfter(false)
    }
  }, [selectedId, loadTail])

  const loadEarlier = useCallback(async () => {
    if (!selectedId || !hasMoreBefore || loadingMoreRef.current) return
    const epoch = requestEpochRef.current
    loadingMoreRef.current = true
    setChunkLoading(true)
    const box = viewerRef.current
    const prevHeight = box?.scrollHeight ?? 0
    const prevTop = box?.scrollTop ?? 0
    try {
      const res = await debugApi.getLogFileContent({
        id: selectedId,
        direction: "backward",
        offset: startOffset,
        limit: CHUNK_LIMIT,
      })
      if (requestEpochRef.current !== epoch) return
      setContent((prev) => {
        const merged = res.content + prev
        if (merged.length > MAX_VIEWER_CHARS) {
          setContentTrimmed(true)
          return merged.slice(0, MAX_VIEWER_CHARS)
        }
        return merged
      })
      setFileSize(res.fileSize)
      setStartOffset(res.startOffset)
      setHasMoreBefore(res.hasMoreBefore)
      window.requestAnimationFrame(() => {
        if (requestEpochRef.current === epoch && box) {
          box.scrollTop = box.scrollHeight - prevHeight + prevTop
        }
      })
    } catch (err) {
      if (requestEpochRef.current === epoch) {
        message.error(err instanceof Error ? err.message : "向前加载失败")
      }
    } finally {
      if (requestEpochRef.current === epoch) {
        loadingMoreRef.current = false
        setChunkLoading(false)
      }
    }
  }, [selectedId, hasMoreBefore, startOffset, message])

  const loadNewer = useCallback(async () => {
    if (!selectedId || loadingMoreRef.current) return
    const epoch = requestEpochRef.current
    loadingMoreRef.current = true
    setChunkLoading(true)
    try {
      const res = await debugApi.getLogFileContent({
        id: selectedId,
        direction: "forward",
        offset: endOffset,
        limit: CHUNK_LIMIT,
      })
      if (requestEpochRef.current !== epoch) return
      if (res.content.length > 0) {
        setContent((prev) => {
          const merged = prev + res.content
          if (merged.length > MAX_VIEWER_CHARS) {
            setContentTrimmed(true)
            return merged.slice(-MAX_VIEWER_CHARS)
          }
          return merged
        })
      }
      setFileSize(res.fileSize)
      setEndOffset(res.endOffset)
      setHasMoreAfter(res.hasMoreAfter)
      if (res.content.length > 0) {
        window.requestAnimationFrame(() => {
          if (requestEpochRef.current === epoch && viewerRef.current) {
            viewerRef.current.scrollTop = viewerRef.current.scrollHeight
          }
        })
      }
    } catch (err) {
      if (requestEpochRef.current === epoch) {
        message.error(err instanceof Error ? err.message : "拉取新增内容失败")
      }
    } finally {
      if (requestEpochRef.current === epoch) {
        loadingMoreRef.current = false
        setChunkLoading(false)
      }
    }
  }, [selectedId, endOffset, message])

  const clearMutation = useMutation({
    mutationFn: (id: string) => debugApi.clearLogFile(id),
    onSuccess: async (_, id) => {
      message.success("日志文件已清空")
      await listQuery.refetch()
      if (id === selectedId) await loadTail(id)
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "清空失败"),
  })

  const deleteMutation = useMutation({
    mutationFn: (id: string) => debugApi.deleteLogFile(id),
    onSuccess: async (res, id) => {
      if (res.deletedCount > 0 && res.failed.length === 0) {
        message.success("日志文件已删除")
        if (id === selectedId) setSelectedId(null)
      } else {
        const errText = res.failed[0]?.error || "删除日志文件失败"
        message.error(errText)
      }
      await listQuery.refetch()
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "删除失败"),
  })

  const handleScroll = () => {
    const box = viewerRef.current
    if (box && box.scrollTop <= 36 && hasMoreBefore && !loadingMoreRef.current) {
      void loadEarlier()
    }
  }

  return (
    <Row gutter={[12, 12]}>
      <Col xs={24} md={8}>
        <LogFileListCard
          files={filteredFiles}
          totalCount={listQuery.data?.totalCount ?? 0}
          totalSizeBytes={listQuery.data?.totalSizeBytes ?? 0}
          filter={fileFilter}
          onFilterChange={setFileFilter}
          selectedId={selectedId}
          onSelect={setSelectedId}
          loading={listQuery.isFetching}
          onRefresh={() => void listQuery.refetch()}
        />
      </Col>

      <Col xs={24} md={16}>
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
            selectedId && (
              <Space wrap size="small">
                <Button
                  size="small"
                  type={wordWrap ? "primary" : "default"}
                  ghost={wordWrap}
                  icon={<MenuUnfoldOutlined />}
                  onClick={() => setWordWrap((w) => !w)}
                >
                  强制换行
                </Button>
                <Button
                  size="small"
                  icon={<ArrowUpOutlined />}
                  disabled={!hasMoreBefore}
                  loading={chunkLoading}
                  onClick={() => void loadEarlier()}
                >
                  更早
                </Button>
                <Button
                  size="small"
                  icon={<ArrowDownOutlined />}
                  loading={chunkLoading}
                  onClick={() => void loadNewer()}
                >
                  {hasMoreAfter ? "加载更多" : "追尾刷新"}
                </Button>
                <Button
                  size="small"
                  icon={<ReloadOutlined />}
                  loading={chunkLoading}
                  onClick={() => void loadTail(selectedId)}
                >
                  重载末尾
                </Button>
                <Popconfirm
                  title="确认清空此日志文件内容？"
                  onConfirm={() => clearMutation.mutate(selectedId)}
                >
                  <Button size="small" icon={<ClearOutlined />} loading={clearMutation.isPending}>
                    清空
                  </Button>
                </Popconfirm>
                <Popconfirm
                  title="确认删除此日志文件？不可恢复"
                  onConfirm={() => deleteMutation.mutate(selectedId)}
                >
                  <Button
                    size="small"
                    danger
                    icon={<DeleteOutlined />}
                    loading={deleteMutation.isPending}
                  >
                    删除
                  </Button>
                </Popconfirm>
              </Space>
            )
          }
        >
          <div
            ref={viewerRef}
            onScroll={handleScroll}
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
                    <Button size="small" type="link" onClick={() => void loadEarlier()}>
                      滚动到顶部或点击加载更早日志...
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
      </Col>
    </Row>
  )
}

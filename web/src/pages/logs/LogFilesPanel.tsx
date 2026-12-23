import { useCallback, useEffect, useMemo, useRef, useState } from "react"
import { App as AntdApp, Col, Row } from "antd"
import { useMutation, useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { LogFileItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { LogFileListCard } from "./LogFileListCard"
import { LogFileViewerCard } from "./LogFileViewerCard"

const CHUNK_LIMIT = 32 * 1024
const MAX_VIEWER_CHARS = 512 * 1024

export function LogFilesPanel() {
  const { message } = AntdApp.useApp()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const [fileFilter, setFileFilter] = useState("")
  const [selectedGroup, setSelectedGroup] = useState("ALL")
  const [hideEmpty, setHideEmpty] = useState(true)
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
  const abortRef = useRef<AbortController | null>(null)
  const contentLenRef = useRef(0)
  const [contentTrimmed, setContentTrimmed] = useState(false)

  useEffect(() => {
    return () => {
      requestEpochRef.current += 1
      loadingMoreRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
    }
  }, [])

  const listQuery = useQuery({
    queryKey: ["log-files"],
    queryFn: ({ signal }) => debugApi.getLogFiles({ signal }),
    enabled: Boolean(token) && !authRequired,
  })

  const groupOptions = useMemo(() => {
    const all = listQuery.data?.files ?? []
    const map = new Map<string, string>()
    all.forEach((f) => {
      if (!map.has(f.group)) map.set(f.group, f.groupLabel)
    })
    return [
      { value: "ALL", label: `全部分组 (${all.length})` },
      ...Array.from(map.entries()).map(([value, label]) => ({
        value,
        label: `${label} (${all.filter((f) => f.group === value).length})`,
      })),
    ]
  }, [listQuery.data])

  const { filteredFiles, hiddenEmptyCount } = useMemo(() => {
    const all = listQuery.data?.files ?? []
    const q = fileFilter.trim().toLowerCase()
    let emptyHidden = 0
    const matched = all.filter((f) => {
      if (selectedGroup !== "ALL" && f.group !== selectedGroup) return false
      if (
        q &&
        !f.name.toLowerCase().includes(q) &&
        !f.relativePath.toLowerCase().includes(q) &&
        !f.groupLabel.toLowerCase().includes(q)
      ) {
        return false
      }
      if (hideEmpty && f.sizeBytes === 0) {
        emptyHidden += 1
        return false
      }
      return true
    })
    return { filteredFiles: matched, hiddenEmptyCount: emptyHidden }
  }, [listQuery.data, selectedGroup, fileFilter, hideEmpty])

  const selectedFile: LogFileItem | undefined = useMemo(
    () => listQuery.data?.files.find((f) => f.id === selectedId),
    [listQuery.data, selectedId],
  )

  const loadTail = useCallback(
    async (id: string) => {
      const epoch = ++requestEpochRef.current
      abortRef.current?.abort()
      const controller = new AbortController()
      abortRef.current = controller
      loadingMoreRef.current = true
      setChunkLoading(true)
      setContent("")
      contentLenRef.current = 0
      setContentTrimmed(false)
      setFileSize(0)
      setStartOffset(0)
      setEndOffset(0)
      setHasMoreBefore(false)
      setHasMoreAfter(false)
      try {
        const res = await debugApi.getLogFileContent(
          { id, direction: "tail", limit: CHUNK_LIMIT },
          { signal: controller.signal },
        )
        if (requestEpochRef.current !== epoch) return
        contentLenRef.current = res.content.length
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
        if (controller.signal.aborted || (err instanceof DOMException && err.name === "AbortError")) {
          return
        }
        if (requestEpochRef.current === epoch) {
          message.error(err instanceof Error ? err.message : "读取日志文件失败")
        }
      } finally {
        if (abortRef.current === controller) abortRef.current = null
        if (requestEpochRef.current === epoch) {
          loadingMoreRef.current = false
          setChunkLoading(false)
        }
      }
    },
    [message],
  )

  useEffect(() => {
    const allFiles = listQuery.data?.files
    if (!allFiles) return
    const exists = selectedId !== null && allFiles.some((f) => f.id === selectedId)
    if (!exists) {
      setSelectedId(filteredFiles[0]?.id ?? null)
    }
  }, [listQuery.data, selectedId, filteredFiles])

  useEffect(() => {
    if (selectedId) {
      void loadTail(selectedId)
    } else {
      requestEpochRef.current += 1
      abortRef.current?.abort()
      abortRef.current = null
      loadingMoreRef.current = false
      setChunkLoading(false)
      contentLenRef.current = 0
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
    const controller = new AbortController()
    abortRef.current = controller
    loadingMoreRef.current = true
    setChunkLoading(true)
    const box = viewerRef.current
    const prevHeight = box?.scrollHeight ?? 0
    const prevTop = box?.scrollTop ?? 0
    let deferUnlock = false
    try {
      const res = await debugApi.getLogFileContent(
        {
          id: selectedId,
          direction: "backward",
          offset: startOffset,
          limit: CHUNK_LIMIT,
        },
        { signal: controller.signal },
      )
      if (requestEpochRef.current !== epoch) return
      const nextLen = contentLenRef.current + res.content.length
      const trimmed = nextLen > MAX_VIEWER_CHARS
      contentLenRef.current = Math.min(nextLen, MAX_VIEWER_CHARS)
      setContent((prev) => {
        const merged = res.content + prev
        return merged.length > MAX_VIEWER_CHARS ? merged.slice(0, MAX_VIEWER_CHARS) : merged
      })
      if (trimmed) setContentTrimmed(true)
      setFileSize(res.fileSize)
      setStartOffset(res.startOffset)
      setHasMoreBefore(res.hasMoreBefore)
      deferUnlock = true
      window.requestAnimationFrame(() => {
        if (requestEpochRef.current === epoch) {
          if (box) {
            box.scrollTop = box.scrollHeight - prevHeight + prevTop
          }
          loadingMoreRef.current = false
          setChunkLoading(false)
        }
      })
    } catch (err) {
      if (controller.signal.aborted || (err instanceof DOMException && err.name === "AbortError")) {
        return
      }
      if (requestEpochRef.current === epoch) {
        message.error(err instanceof Error ? err.message : "向前加载失败")
      }
    } finally {
      if (abortRef.current === controller) abortRef.current = null
      if (!deferUnlock && requestEpochRef.current === epoch) {
        loadingMoreRef.current = false
        setChunkLoading(false)
      }
    }
  }, [selectedId, hasMoreBefore, startOffset, message])

  const loadNewer = useCallback(async () => {
    if (!selectedId || loadingMoreRef.current) return
    // 向上翻页触发 512 KB 尾部裁剪后，endOffset 已与视图尾部脱节，直接重载末尾避免中间产生静默断层
    if (contentTrimmed) {
      await loadTail(selectedId)
      return
    }
    const epoch = requestEpochRef.current
    const controller = new AbortController()
    abortRef.current = controller
    loadingMoreRef.current = true
    setChunkLoading(true)
    try {
      const res = await debugApi.getLogFileContent(
        {
          id: selectedId,
          direction: "forward",
          offset: endOffset,
          limit: CHUNK_LIMIT,
        },
        { signal: controller.signal },
      )
      if (requestEpochRef.current !== epoch) return
      if (res.content.length > 0) {
        const nextLen = contentLenRef.current + res.content.length
        const trimmed = nextLen > MAX_VIEWER_CHARS
        contentLenRef.current = Math.min(nextLen, MAX_VIEWER_CHARS)
        setContent((prev) => {
          const merged = prev + res.content
          return merged.length > MAX_VIEWER_CHARS ? merged.slice(-MAX_VIEWER_CHARS) : merged
        })
        if (trimmed) setContentTrimmed(true)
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
      if (controller.signal.aborted || (err instanceof DOMException && err.name === "AbortError")) {
        return
      }
      if (requestEpochRef.current === epoch) {
        message.error(err instanceof Error ? err.message : "拉取新增内容失败")
      }
    } finally {
      if (abortRef.current === controller) abortRef.current = null
      if (requestEpochRef.current === epoch) {
        loadingMoreRef.current = false
        setChunkLoading(false)
      }
    }
  }, [selectedId, contentTrimmed, endOffset, loadTail, message])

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
    onSuccess: async (res) => {
      if (res.deletedCount > 0 && res.failed.length === 0) {
        message.success("日志文件已删除")
      } else {
        const errText = res.failed[0]?.error || "删除日志文件失败"
        message.error(errText)
      }
      // 先刷新文件列表，再由统一的选中校验 effect 切换到新首项或清空，避免立刻重选已删除文件触发 404
      await listQuery.refetch()
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "删除失败"),
  })

  const handleScroll = () => {
    const box = viewerRef.current
    if (box && box.scrollTop <= 36 && hasMoreBefore && !loadingMoreRef.current && !contentTrimmed) {
      void loadEarlier()
    }
  }

  return (
    <Row gutter={[12, 12]} className="md:h-full md:min-h-0">
      <Col xs={24} md={8} className="md:h-full">
        <LogFileListCard
          files={filteredFiles}
          totalCount={listQuery.data?.totalCount ?? 0}
          totalSizeBytes={listQuery.data?.totalSizeBytes ?? 0}
          groups={groupOptions}
          selectedGroup={selectedGroup}
          onGroupChange={setSelectedGroup}
          hideEmpty={hideEmpty}
          onHideEmptyChange={setHideEmpty}
          hiddenEmptyCount={hiddenEmptyCount}
          filter={fileFilter}
          onFilterChange={setFileFilter}
          selectedId={selectedId}
          onSelect={setSelectedId}
          loading={listQuery.isFetching}
          onRefresh={() => void listQuery.refetch()}
        />
      </Col>

      <Col xs={24} md={16} className="md:h-full">
        <LogFileViewerCard
          selectedFile={selectedFile}
          selectedId={selectedId}
          content={content}
          contentTrimmed={contentTrimmed}
          fileSize={fileSize}
          startOffset={startOffset}
          endOffset={endOffset}
          hasMoreBefore={hasMoreBefore}
          hasMoreAfter={hasMoreAfter}
          chunkLoading={chunkLoading}
          clearing={clearMutation.isPending}
          deleting={deleteMutation.isPending}
          wordWrap={wordWrap}
          viewerRef={viewerRef}
          onToggleWordWrap={() => setWordWrap((w) => !w)}
          onLoadEarlier={() => void loadEarlier()}
          onLoadNewer={() => void loadNewer()}
          onReloadTail={(id) => void loadTail(id)}
          onClearFile={(id) => clearMutation.mutate(id)}
          onDeleteFile={(id) => deleteMutation.mutate(id)}
          onScroll={handleScroll}
        />
      </Col>
    </Row>
  )
}

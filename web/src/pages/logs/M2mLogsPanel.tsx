import { memo, useCallback, useEffect, useRef, useState } from "react"
import {
  App as AntdApp,
  Button,
  Card,
  Input,
  Popconfirm,
  Segmented,
  Select,
  Space,
  Switch,
  Tag,
  Typography,
} from "antd"
import {
  ClearOutlined,
  CopyOutlined,
  PauseCircleOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
} from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { copyCodeText } from "@/components/codeTextUtils"
import { debugApi } from "@/core/api/endpoints"
import type { M2mLogLine, M2mLogSource } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"

const M2M_LINE_REGEX =
  /^\d{4}-\d{2}-\d{2}T(\d{2}:\d{2}:\d{2})(?:\.(\d+))?(?:Z|[+-]\d{2}:\d{2})\s+(?:\[([a-zA-Z]+)]\s+)?(.*)$/
const SYNCTHING_LINE_REGEX =
  /^\d{4}-\d{2}-\d{2}\s+(\d{2}:\d{2}:\d{2})\s+(INF|WRN|ERR|DBG|FTL)\s+(.*)$/
const M2M_CONN_REGEX =
  /^\[([A-Za-z0-9]+)]\s+(\S+)\s+-->\s+(\S+)\s+(match\s+.+?|doesn't match any rule)\s+using\s+(.+)$/

function defaultSourceLabel(source: M2mLogSource): string {
  switch (source) {
    case "m2m":
      return "m2m"
    case "bridge":
      return "Bridge"
    case "syncthing":
      return "Syncthing"
    case "udp2raw":
      return "udp2raw"
  }
}

function levelStyle(levelRaw: string, isStderr: boolean): { label: string; className: string } {
  switch (levelRaw) {
    case "error":
    case "err":
      return { label: "ERR", className: "text-red-500 font-semibold" }
    case "fatal":
    case "ftl":
      return { label: "FTL", className: "text-red-500 font-semibold" }
    case "warning":
    case "warn":
    case "wrn":
      return { label: "WRN", className: "text-amber-500 font-semibold" }
    case "debug":
    case "dbg":
      return { label: "DBG", className: "text-blue-500 font-semibold" }
    case "info":
    case "inf":
      return { label: "INF", className: "text-emerald-600 dark:text-emerald-400 font-semibold" }
    case "":
      return isStderr
        ? { label: "ERR", className: "text-red-500 font-semibold" }
        : { label: "", className: "" }
    default:
      return { label: levelRaw.slice(0, 3).toUpperCase(), className: "opacity-60 font-semibold" }
  }
}

function targetClassName(target: string): string {
  const upper = target.toUpperCase()
  if (upper === "DIRECT") return "text-emerald-600 dark:text-emerald-400 font-semibold"
  if (upper.includes("REJECT") || upper.includes("BLOCK") || upper.includes("DROP")) {
    return "text-red-500 font-semibold"
  }
  return "text-blue-600 dark:text-blue-400 font-semibold"
}

const M2mLogRow = memo(function M2mLogRow({
  line,
  wordWrap,
}: {
  line: M2mLogLine
  wordWrap: boolean
}) {
  const wrapCls = wordWrap ? "break-all whitespace-pre-wrap" : "whitespace-pre"
  const stMatch = SYNCTHING_LINE_REGEX.exec(line.text)
  if (stMatch) {
    const timePart = stMatch[1]
    const levelRaw = stMatch[2].toLowerCase()
    const body = stMatch[3] || ""
    const level = levelStyle(levelRaw, line.isStderr)
    const bodyCls =
      levelRaw === "err" || levelRaw === "ftl"
        ? "text-red-500"
        : levelRaw === "wrn"
          ? "text-amber-500"
          : ""
    return (
      <div className={wrapCls} title={line.text}>
        <span className="opacity-55">{timePart}</span>{" "}
        <span className={level.className}>{level.label} </span>
        <span className={bodyCls}>{body}</span>
      </div>
    )
  }

  const match = M2M_LINE_REGEX.exec(line.text)

  if (!match) {
    return (
      <div className={`${wrapCls} ${line.isStderr ? "text-red-500" : ""}`} title={line.text}>
        {line.text}
      </div>
    )
  }

  const timePart = match[1]
  const fracPart = match[2] || ""
  const levelRaw = (match[3] || "").toLowerCase()
  const body = match[4] || ""
  const shortTime = fracPart ? `${timePart}.${fracPart.padEnd(3, "0").slice(0, 3)}` : timePart
  const level = levelStyle(levelRaw, line.isStderr)
  const connMatch = M2M_CONN_REGEX.exec(body)

  if (connMatch) {
    const proto = connMatch[1].toUpperCase()
    const dst = connMatch[3]
    const reasonRaw = connMatch[4]
    const target = connMatch[5].trim()
    const shortReason =
      reasonRaw === "doesn't match any rule"
        ? "no-match"
        : reasonRaw.startsWith("match ")
          ? reasonRaw.slice(6)
          : reasonRaw

    return (
      <div className={wrapCls} title={line.text}>
        <span className="opacity-55">{shortTime}</span>{" "}
        {level.label && <span className={level.className}>{level.label} </span>}
        <span className="font-medium text-sky-600 dark:text-sky-400">[{proto}]</span>{" "}
        <span className="font-medium">{dst}</span>{" "}
        <span className="opacity-65">{shortReason} → </span>
        <span className={targetClassName(target)}>{target}</span>
      </div>
    )
  }

  const bodyCls =
    line.isStderr || levelRaw === "error" || levelRaw === "err" || levelRaw === "fatal"
      ? "text-red-500"
      : levelRaw === "warning" || levelRaw === "warn"
        ? "text-amber-500"
        : ""

  return (
    <div className={wrapCls} title={line.text}>
      <span className="opacity-55">{shortTime}</span>{" "}
      {level.label && <span className={level.className}>{level.label} </span>}
      <span className={bodyCls}>{body}</span>
    </div>
  )
})

interface M2mLogsPanelProps {
  source: M2mLogSource
  active: boolean
}

/** 进程日志查看面板（支持 m2m / Bridge / Syncthing / udp2raw），支持简化时间、语法高亮与轮询刷新。 */
export function M2mLogsPanel({ source, active }: M2mLogsPanelProps) {
  const { message } = AntdApp.useApp()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const [lines, setLines] = useState<M2mLogLine[]>([])
  const [label, setLabel] = useState(defaultSourceLabel(source))
  const [running, setRunning] = useState(false)
  const [hasEverStarted, setHasEverStarted] = useState(false)
  const [totalCount, setTotalCount] = useState(0)
  const [stderrCount, setStderrCount] = useState(0)
  const [instances, setInstances] = useState<string[]>([])
  const [selectedInstance, setSelectedInstance] = useState<string>("")
  const [onlyStderr, setOnlyStderr] = useState(false)
  const [keyword, setKeyword] = useState("")
  const [debouncedKeyword, setDebouncedKeyword] = useState("")
  const [polling, setPolling] = useState(true)
  const [autoScroll, setAutoScroll] = useState(true)
  const [wordWrap, setWordWrap] = useState(true)
  const [loading, setLoading] = useState(false)

  const listRef = useRef<HTMLDivElement | null>(null)
  const inFlightRef = useRef(false)
  const lastMetaRef = useRef("")
  const epochRef = useRef(0)
  const abortRef = useRef<AbortController | null>(null)
  const selectedInstanceRef = useRef("")

  useEffect(() => {
    return () => {
      epochRef.current += 1
      inFlightRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
    }
  }, [])

  useEffect(() => {
    const t = window.setTimeout(() => setDebouncedKeyword(keyword), 300)
    return () => window.clearTimeout(t)
  }, [keyword])

  const fetchLogs = useCallback(
    async (force: boolean) => {
      if (!token || authRequired || !active) return
      if (!force && inFlightRef.current) return
      const epoch = force ? ++epochRef.current : epochRef.current
      if (force) abortRef.current?.abort()
      const controller = new AbortController()
      abortRef.current = controller
      inFlightRef.current = true
      if (force) setLoading(true)
      try {
        const activeName = selectedInstanceRef.current
        const res = await debugApi.getM2mLogs(
          {
            source,
            name: source === "udp2raw" && activeName ? activeName : undefined,
            onlyStderr: source !== "udp2raw" && onlyStderr ? true : undefined,
            q: debouncedKeyword.trim() || undefined,
            limit: 500,
            sinceMeta: force ? undefined : lastMetaRef.current || undefined,
          },
          { signal: controller.signal },
        )
        if (epochRef.current !== epoch) return
        setLabel(res.label)
        setRunning(res.running)
        setHasEverStarted(res.hasEverStarted)
        if (Array.isArray(res.instances)) {
          setInstances(res.instances)
        }
        if (
          source === "udp2raw" &&
          typeof res.activeInstance === "string" &&
          res.activeInstance !== selectedInstanceRef.current
        ) {
          selectedInstanceRef.current = res.activeInstance
          setSelectedInstance(res.activeInstance)
        }
        if (res.notModified) return
        if (typeof res.totalCount === "number") setTotalCount(res.totalCount)
        if (typeof res.stderrCount === "number") setStderrCount(res.stderrCount)
        const metaKey =
          res.metaKey ??
          `${res.stdoutModifiedMs}:${res.stdoutSize}:${res.stderrModifiedMs}:${res.stderrSize}:${onlyStderr}:${debouncedKeyword.trim()}:500`
        if (force || metaKey !== lastMetaRef.current) {
          lastMetaRef.current = metaKey
          setLines(res.items)
        }
      } catch (err) {
        if (controller.signal.aborted || (err instanceof DOMException && err.name === "AbortError")) {
          return
        }
        if (force && epochRef.current === epoch) {
          message.error(err instanceof Error ? err.message : `加载 ${source} 日志失败`)
        }
      } finally {
        if (abortRef.current === controller) {
          abortRef.current = null
        }
        if (epochRef.current === epoch) {
          inFlightRef.current = false
          if (force) setLoading(false)
        }
      }
    },
    [token, authRequired, active, source, onlyStderr, debouncedKeyword, message],
  )

  useEffect(() => {
    if (!active) {
      epochRef.current += 1
      inFlightRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
      setLoading(false)
      return
    }
    lastMetaRef.current = ""
    void fetchLogs(true)
  }, [active, fetchLogs])

  useEffect(() => {
    if (!polling || !token || authRequired || !active) return
    const timer = window.setInterval(() => {
      if (!document.hidden) void fetchLogs(false)
    }, 2_000)
    return () => window.clearInterval(timer)
  }, [polling, token, authRequired, active, fetchLogs])

  useEffect(() => {
    if (!active || !autoScroll) return
    const raf = window.requestAnimationFrame(() => {
      if (listRef.current) {
        listRef.current.scrollTop = listRef.current.scrollHeight
      }
    })
    return () => window.cancelAnimationFrame(raf)
  }, [lines, autoScroll, active])

  const clearMutation = useMutation({
    mutationFn: () =>
      debugApi.clearM2mLogs(
        source,
        source === "udp2raw" && selectedInstance ? selectedInstance : undefined,
      ),
    onSuccess: () => {
      epochRef.current += 1
      inFlightRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
      setLoading(false)
      lastMetaRef.current = ""
      setLines([])
      setTotalCount(0)
      setStderrCount(0)
      message.success(`已清空 ${label} 日志`)
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "清空失败"),
  })

  const handleCopy = async () => {
    if (lines.length === 0) {
      message.info("暂无日志")
      return
    }
    const ok = await copyCodeText(lines.map((l) => l.text).join("\n"))
    if (ok) {
      message.success("已复制原始日志")
    } else {
      message.error("复制失败")
    }
  }

  return (
    <Card size="small" className="logs-fill-card">
      <div className="mb-3 flex shrink-0 flex-wrap items-center justify-between gap-2">
        <Space wrap size={8}>
          <Tag color={running ? "green" : "default"} className="!m-0">
            {running ? "● 运行中" : "已停止"}
          </Tag>
          {source === "udp2raw" ? (
            <>
              {instances.length > 0 && (
                <Select
                  size="small"
                  aria-label="选择 udp2raw 实例"
                  value={selectedInstance || instances[0]}
                  onChange={(v) => {
                    selectedInstanceRef.current = v
                    lastMetaRef.current = ""
                    setSelectedInstance(v)
                    void fetchLogs(true)
                  }}
                  style={{ minWidth: 140 }}
                  options={instances.map((n) => ({ label: n, value: n }))}
                />
              )}
              <Typography.Text type="secondary" className="text-xs">
                共 {totalCount} 行
              </Typography.Text>
            </>
          ) : (
            <Segmented
              size="small"
              value={onlyStderr ? "stderr" : "all"}
              onChange={(v) => setOnlyStderr(v === "stderr")}
              options={[
                { label: `全部 (${totalCount})`, value: "all" },
                {
                  label:
                    source === "syncthing"
                      ? `仅告警/错误 (${stderrCount})`
                      : `仅 stderr (${stderrCount})`,
                  value: "stderr",
                },
              ]}
            />
          )}
          <Input
            allowClear
            size="small"
            placeholder="关键词过滤"
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            className="w-full sm:w-[200px]"
          />
          {source === "m2m" && (
            <Button
              size="small"
              type={keyword === "DNS" ? "primary" : "default"}
              onClick={() => setKeyword((prev) => (prev === "DNS" ? "" : "DNS"))}
            >
              DNS
            </Button>
          )}
          <Space size={6}>
            <Switch
              size="small"
              aria-label="自动滚动"
              checked={autoScroll}
              onChange={setAutoScroll}
            />
            <Typography.Text className="text-xs">自动滚动</Typography.Text>
          </Space>
          <Space size={6}>
            <Switch
              size="small"
              aria-label="自动换行"
              checked={wordWrap}
              onChange={setWordWrap}
            />
            <Typography.Text className="text-xs">换行</Typography.Text>
          </Space>
        </Space>

        <Space wrap size={6}>
          <Button
            size="small"
            icon={polling ? <PauseCircleOutlined /> : <PlayCircleOutlined />}
            onClick={() => setPolling((p) => !p)}
          >
            {polling ? "暂停" : "继续"}
          </Button>
          <Button size="small" icon={<CopyOutlined />} onClick={() => void handleCopy()}>
            复制
          </Button>
          <Button
            size="small"
            icon={<ReloadOutlined />}
            loading={loading}
            onClick={() => void fetchLogs(true)}
          >
            刷新
          </Button>
          <Popconfirm title={`确认清空 ${label} 日志？`} onConfirm={() => clearMutation.mutate()}>
            <Button size="small" danger icon={<ClearOutlined />} loading={clearMutation.isPending}>
              清空
            </Button>
          </Popconfirm>
        </Space>
      </div>

      <div
        ref={listRef}
        className="mono h-[60vh] min-h-72 overflow-auto rounded border border-black/10 bg-black/[0.02] p-2 text-xs leading-5 md:h-auto md:min-h-0 md:flex-1 dark:border-white/10 dark:bg-white/[0.02]"
      >
        {lines.length === 0 ? (
          <div className="py-12 text-center opacity-50">
            {source === "udp2raw" && instances.length === 0
              ? "当前配置未启用 udp2raw 实例"
              : !hasEverStarted
                ? `${label} 尚未启动过`
                : onlyStderr
                  ? source === "syncthing"
                    ? "暂无告警或错误日志"
                    : "暂无 stderr 输出"
                  : "暂无匹配的日志"}
          </div>
        ) : (
          lines.map((line, idx) => <M2mLogRow key={idx} line={line} wordWrap={wordWrap} />)
        )}
      </div>
    </Card>
  )
}

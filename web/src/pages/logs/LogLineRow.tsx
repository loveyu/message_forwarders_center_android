import { memo } from "react"
import { Button, Tag } from "antd"
import { CodeOutlined } from "@ant-design/icons"
import { CodeBlock } from "@/components/CodeBlock"
import type { LogItem } from "@/core/api/types"

const LEVEL_COLORS: Record<string, string> = {
  DEBUG: "default",
  INFO: "blue",
  WARN: "orange",
  ERROR: "red",
}

interface LogLineRowProps {
  log: LogItem
  expanded: boolean
  wrapContext: boolean
  onToggleExpand: (id: number) => void
}

/** 实时日志单行渲染（memo 隔离，降低 1500 行增量轮询时的 DOM diff 开销）。 */
export const LogLineRow = memo(function LogLineRow({
  log,
  expanded,
  wrapContext,
  onToggleExpand,
}: LogLineRowProps) {
  return (
    <div className="border-b border-black/5 py-1 last:border-b-0 dark:border-white/5">
      <span className="mr-2 opacity-50">#{log.id}</span>
      <span className="mr-2 opacity-60">{log.timestamp}</span>
      <Tag
        color={LEVEL_COLORS[log.level] || "default"}
        className="!mr-1.5 !px-1 !text-[11px] !leading-4"
      >
        {log.level}
      </Tag>
      <Tag className="!mr-1.5 !px-1 !text-[11px] !leading-4">{log.tag}</Tag>
      <span className="break-all whitespace-pre-wrap">{log.message}</span>
      {log.context && (
        <div className="mt-1">
          <div className="mb-1 flex items-center justify-end">
            <Button
              size="small"
              type="link"
              icon={<CodeOutlined />}
              className="!h-4 !px-1 !text-[11px]"
              onClick={() => onToggleExpand(log.id)}
            >
              {expanded ? "切回精简视图" : "高亮 / 格式化查看"}
            </Button>
          </div>
          {expanded ? (
            <CodeBlock
              value={log.context}
              language="auto"
              title="Context"
              compact
              defaultWrap={wrapContext}
              maxHeight="260px"
            />
          ) : (
            <pre
              className={`m-0 overflow-x-auto rounded bg-black/5 p-1.5 text-[11px] dark:bg-white/5 ${
                wrapContext ? "whitespace-pre-wrap break-all" : "whitespace-pre"
              }`}
            >
              {log.context}
            </pre>
          )}
        </div>
      )}
    </div>
  )
})

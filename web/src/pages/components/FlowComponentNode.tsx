import { memo } from "react"
import { Handle, Position, type NodeProps } from "@xyflow/react"
import { Badge, Tag } from "antd"
import { getComponentHealth, getTypeMeta, HEALTH_META } from "./componentHelpers"
import type { FlowComponentNodeType, FlowTraceTone } from "./flowLayout"

const TONE_BORDER: Record<FlowTraceTone, string> = {
  success: "border-emerald-500 ring-2 ring-emerald-500/25",
  info: "border-blue-500 ring-2 ring-blue-500/25",
  warning: "border-amber-500 ring-2 ring-amber-500/30",
  error: "border-red-500 ring-2 ring-red-500/30",
  neutral: "border-neutral-400",
}

const TONE_TAG: Record<FlowTraceTone, string> = {
  success: "success",
  info: "processing",
  warning: "warning",
  error: "error",
  neutral: "default",
}

export const FlowComponentNode = memo(function FlowComponentNode({
  data,
  selected,
}: NodeProps<FlowComponentNodeType>) {
  const { component, directionTag, subtitle, dimmed, traceTone, traceBadge, traceReason } = data
  const typeMeta = getTypeMeta(component.type)
  const health = getComponentHealth(component)
  const healthMeta = HEALTH_META[health]

  const borderClass = traceTone
    ? TONE_BORDER[traceTone]
    : selected
      ? "border-blue-500 ring-2 ring-blue-500/30"
      : health === "error"
        ? "border-red-400/80"
        : health === "stopped"
          ? "border-amber-400/80"
          : "border-black/15 dark:border-white/15"

  return (
    <div
      className={`w-[244px] rounded-lg border bg-[var(--app-header-bg)] px-3 py-2 shadow-sm transition-all ${borderClass} ${
        dimmed ? "opacity-25" : "opacity-100"
      }`}
    >
      <Handle
        type="target"
        position={Position.Left}
        className="!h-2 !w-2 !border-0 !bg-slate-400"
      />

      <div className="mb-1 flex items-center justify-between gap-1.5">
        <div className="flex min-w-0 items-center gap-1.5">
          <span
            className="h-2 w-2 shrink-0 rounded-full"
            style={{ backgroundColor: typeMeta.dotColor }}
          />
          <span className="truncate text-[11px] text-black/60 dark:text-white/60">
            {typeMeta.shortLabel}
            {directionTag ? ` · ${directionTag}` : ""}
          </span>
        </div>
        <Badge status={healthMeta.badgeStatus} text={<span className="text-[11px]">{healthMeta.label}</span>} />
      </div>

      <div className="mono truncate text-xs font-semibold text-black/90 dark:text-white/90" title={component.name}>
        {component.name}
      </div>

      {subtitle && (
        <div className="mono mt-0.5 truncate text-[11px] text-black/55 dark:text-white/55" title={subtitle}>
          {subtitle}
        </div>
      )}

      {traceBadge && traceTone && (
        <div className="mt-1.5 flex items-center justify-between gap-1 border-t border-black/8 pt-1.5 dark:border-white/10">
          <Tag color={TONE_TAG[traceTone]} className="!m-0 text-[11px]">
            {traceBadge}
          </Tag>
        </div>
      )}

      {traceReason && (
        <div
          className="mono mt-1 line-clamp-2 rounded bg-amber-500/12 px-1.5 py-0.5 text-[10px] leading-snug text-amber-700 dark:text-amber-300"
          title={traceReason}
        >
          {traceReason}
        </div>
      )}

      <Handle
        type="source"
        position={Position.Right}
        className="!h-2 !w-2 !border-0 !bg-slate-400"
      />
    </div>
  )
})

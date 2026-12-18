import type {
  ComponentItem,
  ComponentTopology,
  OutputTraceItem,
  RuleTraceDetail,
} from "@/core/api/types"
import { getOutputStatusMeta, getTraceStatusMeta } from "@/pages/traces/traceHelpers"
import { getComponentHealth, getComponentKey } from "./componentHelpers"

export type FlowTraceTone = "success" | "info" | "warning" | "error" | "neutral"

export interface RawFlowNode {
  nodeId: string
  col: number
  component: ComponentItem
  componentKey: string
  directionTag?: "入站" | "出站"
}

export interface RawFlowEdge {
  id: string
  source: string
  target: string
  kind: string
  label?: string
}

export interface TraceNodeOverlay {
  tone: FlowTraceTone
  badge: string
  reason?: string
}

export interface TraceEdgeOverlay {
  tone: FlowTraceTone
  label?: string
  dashed?: boolean
  animated?: boolean
}

export interface TraceOverlayComputation {
  nodeOverlays: Map<string, TraceNodeOverlay>
  edgeOverlays: Map<string, TraceEdgeOverlay>
  activeNodes: Set<string>
}

export const TONE_HEX: Record<FlowTraceTone, string> = {
  success: "#52c41a",
  info: "#1677ff",
  warning: "#faad14",
  error: "#ff4d4f",
  neutral: "#8c8c8c",
}

function outputStatusToTone(status: string): FlowTraceTone {
  if (status === "sent" || status === "dispatched" || status === "dry_run") return "success"
  if (status === "enqueued" || status === "dispatching") return "info"
  if (status.startsWith("skipped") || status === "dropped_by_plugin") return "warning"
  return "error"
}

function pickHigherPriorityTone(a: FlowTraceTone | undefined, b: FlowTraceTone): FlowTraceTone {
  if (!a) return b
  const rank: Record<FlowTraceTone, number> = {
    error: 5,
    warning: 4,
    info: 3,
    success: 2,
    neutral: 1,
  }
  return rank[b] >= rank[a] ? b : a
}

/** 计算指定调用链在组件流程图上的节点与边叠加状态。 */
export function computeTraceOverlays(
  traceDetail: RuleTraceDetail | null,
  allItems: ComponentItem[],
  topology: ComponentTopology | undefined,
  rawNodeMap: Map<string, RawFlowNode>,
  rawEdges: RawFlowEdge[],
): TraceOverlayComputation {
  const nodeOverlays = new Map<string, TraceNodeOverlay>()
  const edgeOverlays = new Map<string, TraceEdgeOverlay>()
  const activeNodes = new Set<string>()

  if (!traceDetail) {
    return { nodeOverlays, edgeOverlays, activeNodes }
  }

  const sourceKeys = topology?.sourceMap[traceDetail.source] ?? []
  const inputKeys =
    sourceKeys.length > 0
      ? sourceKeys
      : allItems
          .filter(
            (item) =>
              item.type !== "LINK" &&
              item.type !== "RULE" &&
              item.type !== "OUTPUT" &&
              item.type !== "QUEUE" &&
              (item.name === traceDetail.source ||
                item.id === traceDetail.source ||
                item.id.startsWith(`${traceDetail.source}@`)),
          )
          .map((item) => getComponentKey(item))

  const traceMeta = getTraceStatusMeta(traceDetail.status)
  const isShortCircuitWarn = traceDetail.status === "dropped" || traceDetail.status === "paused"
  const inputTone: FlowTraceTone = isShortCircuitWarn ? "warning" : "success"

  for (const inputKey of inputKeys) {
    if (!rawNodeMap.has(inputKey)) continue
    activeNodes.add(inputKey)
    nodeOverlays.set(inputKey, {
      tone: inputTone,
      badge: isShortCircuitWarn ? traceMeta.label : `触发 · ${traceDetail.inputSize}B`,
      reason: isShortCircuitWarn ? traceDetail.summary : undefined,
    })

    for (const edge of rawEdges) {
      if (edge.kind === "link_in" && edge.target === inputKey) {
        activeNodes.add(edge.source)
        edgeOverlays.set(edge.id, { tone: "info", animated: true })
        const linkNode = rawNodeMap.get(edge.source)
        if (linkNode && !nodeOverlays.has(edge.source)) {
          const h = getComponentHealth(linkNode.component)
          nodeOverlays.set(edge.source, {
            tone: h === "running" ? "success" : h === "error" ? "error" : "warning",
            badge: "入站链接",
          })
        }
      }
    }
  }

  for (const rule of traceDetail.detail?.rules ?? []) {
    const ruleNodeId = `RULE:${rule.ruleName}`
    const outputs: OutputTraceItem[] = rule.steps.flatMap((s) => s.outputs)
    let ruleTone: FlowTraceTone = rule.error ? "error" : "success"
    if (!rule.error && outputs.length === 0) {
      ruleTone = "warning"
    } else {
      for (const out of outputs) {
        ruleTone = pickHigherPriorityTone(ruleTone, outputStatusToTone(out.status))
      }
    }

    if (rawNodeMap.has(ruleNodeId)) {
      activeNodes.add(ruleNodeId)
      nodeOverlays.set(ruleNodeId, {
        tone: ruleTone,
        badge: rule.error
          ? "规则异常"
          : outputs.length === 0
            ? `${rule.stepCount}步 · 已过滤`
            : `${rule.stepCount}步 · ${outputs.length}输出`,
        reason: rule.error,
      })
    }

    for (const inputKey of inputKeys) {
      for (const edge of rawEdges) {
        if (edge.source === inputKey && edge.target === ruleNodeId) {
          edgeOverlays.set(edge.id, {
            tone: rule.error ? "error" : "success",
            animated: true,
          })
        }
      }
    }

    for (const out of outputs) {
      const outNodeId = `OUTPUT:${out.name}`
      const outTone = outputStatusToTone(out.status)
      const outMeta = getOutputStatusMeta(out.status)

      if (rawNodeMap.has(outNodeId)) {
        activeNodes.add(outNodeId)
        const existing = nodeOverlays.get(outNodeId)
        nodeOverlays.set(outNodeId, {
          tone: pickHigherPriorityTone(existing?.tone, outTone),
          badge: out.elapsedMs != null ? `${outMeta.label} · ${out.elapsedMs}ms` : outMeta.label,
          reason: out.reason ?? existing?.reason,
        })
      }

      for (const edge of rawEdges) {
        if (edge.source === ruleNodeId && edge.target === outNodeId && edge.kind === "rule_to") {
          edgeOverlays.set(edge.id, {
            tone: outTone,
            label: outMeta.label,
            dashed: outTone === "warning" || outTone === "error",
            animated: outTone === "success" || outTone === "info",
          })
        }
      }

      if (out.queueName) {
        const qNodeId = `QUEUE:queue:${out.queueName}`
        if (rawNodeMap.has(qNodeId)) {
          activeNodes.add(qNodeId)
          nodeOverlays.set(qNodeId, {
            tone: outTone,
            badge: out.status === "enqueued" ? "已入队" : outMeta.label,
          })
          for (const edge of rawEdges) {
            if (edge.source === outNodeId && edge.target === qNodeId) {
              edgeOverlays.set(edge.id, {
                tone: outTone,
                label: edge.label,
                animated: out.status === "enqueued",
                dashed: out.status !== "enqueued",
              })
            }
          }
        }
      }

      for (const edge of rawEdges) {
        if (edge.kind === "output_link" && edge.source === outNodeId) {
          activeNodes.add(edge.target)
          const linkNode = rawNodeMap.get(edge.target)
          const linkHealth = linkNode ? getComponentHealth(linkNode.component) : "stopped"
          const linkTone: FlowTraceTone =
            linkHealth === "running"
              ? outTone
              : linkHealth === "error" || linkHealth === "stopped"
                ? "error"
                : "warning"
          if (linkNode) {
            nodeOverlays.set(edge.target, {
              tone: linkTone,
              badge:
                linkHealth === "running"
                  ? "已连接"
                  : linkHealth === "disabled"
                    ? "条件未满足"
                    : "未连接/异常",
              reason: linkNode.component.error || linkNode.component.notEnabledReason,
            })
          }
          edgeOverlays.set(edge.id, {
            tone: linkTone,
            dashed: linkTone === "warning" || linkTone === "error",
            animated: linkTone === "success" || linkTone === "info",
          })
        }
      }
    }
  }

  return { nodeOverlays, edgeOverlays, activeNodes }
}

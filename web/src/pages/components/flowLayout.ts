import { MarkerType, type Edge, type Node } from "@xyflow/react"
import type { ComponentItem, ComponentTopology, RuleTraceDetail } from "@/core/api/types"
import { extractComponentSummary, getComponentKey, getTypeMeta } from "./componentHelpers"
import {
  computeTraceOverlays,
  TONE_HEX,
  type FlowTraceTone,
  type RawFlowEdge,
  type RawFlowNode,
} from "./flowTraceOverlay"

export type { FlowTraceTone } from "./flowTraceOverlay"

export interface FlowNodeData extends Record<string, unknown> {
  component: ComponentItem
  componentKey: string
  directionTag?: "入站" | "出站"
  subtitle: string
  dimmed: boolean
  highlighted: boolean
  traceTone?: FlowTraceTone
  traceBadge?: string
  traceReason?: string
}

export type FlowComponentNodeType = Node<FlowNodeData, "componentNode">

const COL_X = [24, 384, 744, 1104, 1464]
const ROW_GAP_COMPACT = 96
const ROW_GAP_TRACE = 132

export interface BuildFlowGraphInput {
  allItems: ComponentItem[]
  topology?: ComponentTopology
  matchedKeys: Set<string>
  hasActiveFilter: boolean
  traceDetail: RuleTraceDetail | null
  onlyTraceNodes: boolean
  focusedNodeId: string | null
  isDark: boolean
}

export interface BuildFlowGraphResult {
  nodes: FlowComponentNodeType[]
  edges: Edge[]
  columnCounts: [number, number, number, number, number]
}

export function buildFlowGraph({
  allItems,
  topology,
  matchedKeys,
  hasActiveFilter,
  traceDetail,
  onlyTraceNodes,
  focusedNodeId,
  isDark,
}: BuildFlowGraphInput): BuildFlowGraphResult {
  const topoEdges = topology?.edges ?? []
  const ingressLinkKeys = new Set<string>()
  const egressLinkKeys = new Set<string>()
  for (const e of topoEdges) {
    if (e.kind === "link_in") ingressLinkKeys.add(e.fromKey)
    if (e.kind === "output_link") egressLinkKeys.add(e.toKey)
  }

  // 1. 生成 5 列逻辑节点（双向 Link 拆分为入站/出站镜像节点，避免回头交叉边）
  const rawNodes: RawFlowNode[] = []
  const rawNodeMap = new Map<string, RawFlowNode>()

  const pushNode = (node: RawFlowNode) => {
    if (rawNodeMap.has(node.nodeId)) return
    rawNodeMap.set(node.nodeId, node)
    rawNodes.push(node)
  }

  for (const item of allItems) {
    // 非消息转发链路组件（插件核心、脚本、本地检查清单）不占消息拓扑泳道
    if (item.type === "PLUGIN" || item.type === "SCRIPT" || item.id === "local_app_check") {
      continue
    }
    const key = getComponentKey(item)
    if (item.type === "LINK") {
      const isIn = ingressLinkKeys.has(key)
      const isOut = egressLinkKeys.has(key)
      if (isIn || (!isIn && !isOut)) {
        pushNode({
          nodeId: `in:${key}`,
          col: 0,
          component: item,
          componentKey: key,
          directionTag: isIn && isOut ? "入站" : undefined,
        })
      }
      if (isOut) {
        pushNode({
          nodeId: `out:${key}`,
          col: 4,
          component: item,
          componentKey: key,
          directionTag: isIn ? "出站" : undefined,
        })
      }
      continue
    }

    let col = 1
    if (item.type === "RULE") col = 2
    else if (item.type === "OUTPUT") col = 3
    else if (item.type === "QUEUE") col = 4

    pushNode({ nodeId: key, col, component: item, componentKey: key })
  }

  // 2. 映射拓扑边
  const rawEdges: RawFlowEdge[] = []
  for (const e of topoEdges) {
    const source = e.kind === "link_in" ? `in:${e.fromKey}` : e.fromKey
    const target = e.kind === "output_link" ? `out:${e.toKey}` : e.toKey
    if (!rawNodeMap.has(source) || !rawNodeMap.has(target)) continue
    rawEdges.push({
      id: `${source}__${target}__${e.kind}`,
      source,
      target,
      kind: e.kind,
      label: e.label,
    })
  }

  // 3. 计算 Trace 叠加高亮信息
  const { nodeOverlays, edgeOverlays, activeNodes } = computeTraceOverlays(
    traceDetail,
    allItems,
    topology,
    rawNodeMap,
    rawEdges,
  )

  // 4. 按需裁剪至本次 Trace 子图
  const visibleRawNodes =
    traceDetail && onlyTraceNodes && activeNodes.size > 0
      ? rawNodes.filter((n) => activeNodes.has(n.nodeId))
      : rawNodes
  const visibleIdSet = new Set(visibleRawNodes.map((n) => n.nodeId))
  const visibleRawEdges = rawEdges.filter(
    (e) => visibleIdSet.has(e.source) && visibleIdSet.has(e.target),
  )

  // 5. 点击节点的上下游焦点遍历
  const { focusNeighbors, focusEdgeIds } = collectFocusSubgraph(
    focusedNodeId,
    visibleIdSet,
    visibleRawEdges,
  )
  const hasActiveFocus = focusNeighbors.size > 0

  // 6. 分层坐标排序与节点组装（预构建入边邻接表，避免 sort 比较器内 O(E) 线性扫边）
  const columns: RawFlowNode[][] = [[], [], [], [], []]
  for (const n of visibleRawNodes) {
    columns[n.col].push(n)
  }

  const incomingSources = new Map<string, string[]>()
  for (const e of visibleRawEdges) {
    const list = incomingSources.get(e.target)
    if (list) list.push(e.source)
    else incomingSources.set(e.target, [e.source])
  }

  const rowOrder = new Map<string, number>()
  columns[0].sort((a, b) => a.component.name.localeCompare(b.component.name))
  columns[0].forEach((n, idx) => rowOrder.set(n.nodeId, idx))

  for (let col = 1; col < columns.length; col++) {
    const avgRowCache = new Map<string, number>()
    for (const n of columns[col]) {
      avgRowCache.set(n.nodeId, averageParentRow(n.nodeId, incomingSources, rowOrder))
    }
    columns[col].sort((a, b) => {
      const avgA = avgRowCache.get(a.nodeId) ?? 9999
      const avgB = avgRowCache.get(b.nodeId) ?? 9999
      if (avgA !== avgB) return avgA - avgB
      const orderDiff = getTypeMeta(a.component.type).order - getTypeMeta(b.component.type).order
      if (orderDiff !== 0) return orderDiff
      return a.component.name.localeCompare(b.component.name)
    })
    columns[col].forEach((n, idx) => rowOrder.set(n.nodeId, idx))
  }

  const rowGap = traceDetail && onlyTraceNodes ? ROW_GAP_TRACE : ROW_GAP_COMPACT
  const maxRows = Math.max(1, ...columns.map((c) => c.length))
  const totalHeight = maxRows * rowGap

  const nodes: FlowComponentNodeType[] = []
  for (let col = 0; col < columns.length; col++) {
    const colNodes = columns[col]
    const colHeight = colNodes.length * rowGap
    const startY = Math.max(24, Math.round((totalHeight - colHeight) / 2) + 24)
    colNodes.forEach((rn, idx) => {
      const summary = extractComponentSummary(rn.component)
      const traceOverlay = nodeOverlays.get(rn.nodeId)
      const dimmedByTrace = Boolean(traceDetail && !onlyTraceNodes && !activeNodes.has(rn.nodeId))
      const dimmedByFocus = hasActiveFocus && !focusNeighbors.has(rn.nodeId)
      const dimmedByFilter = Boolean(hasActiveFilter && !matchedKeys.has(rn.componentKey))

      nodes.push({
        id: rn.nodeId,
        type: "componentNode",
        position: { x: COL_X[col], y: startY + idx * rowGap },
        data: {
          component: rn.component,
          componentKey: rn.componentKey,
          directionTag: rn.directionTag,
          subtitle: summary.primaryText || summary.badges.join(" · "),
          dimmed: dimmedByTrace || dimmedByFocus || dimmedByFilter,
          highlighted:
            Boolean(traceOverlay) ||
            (hasActiveFocus && focusNeighbors.has(rn.nodeId)) ||
            (hasActiveFilter && matchedKeys.has(rn.componentKey)),
          traceTone: traceOverlay?.tone,
          traceBadge: traceOverlay?.badge,
          traceReason: traceOverlay?.reason,
        },
      })
    })
  }

  const baseStroke = isDark ? "rgba(255,255,255,0.22)" : "rgba(0,0,0,0.22)"
  const edges: Edge[] = visibleRawEdges.map((re) => {
    const traceEdge = edgeOverlays.get(re.id)
    const isDashedKind = re.kind === "rule_error" || re.kind === "output_fail_queue"
    const isFocusHit = focusEdgeIds.has(re.id)
    const stroke = traceEdge
      ? TONE_HEX[traceEdge.tone]
      : isFocusHit
        ? "#1677ff"
        : isDashedKind
          ? "#fa8c16"
          : baseStroke
    const dimmed =
      (Boolean(traceDetail) && !onlyTraceNodes && !traceEdge) || (hasActiveFocus && !isFocusHit)

    return {
      id: re.id,
      source: re.source,
      target: re.target,
      type: "default",
      animated: Boolean(traceEdge?.animated || isFocusHit),
      label: traceEdge?.label ?? re.label,
      labelStyle: {
        fontSize: 10,
        fill: traceEdge ? TONE_HEX[traceEdge.tone] : isDark ? "#cbd5e1" : "#475569",
        fontWeight: traceEdge ? 600 : 400,
      },
      labelBgStyle: {
        fill: isDark ? "#1f1f1f" : "#ffffff",
        fillOpacity: 0.9,
      },
      style: {
        stroke,
        strokeWidth: traceEdge ? 2.5 : isFocusHit ? 2 : 1.3,
        strokeDasharray: traceEdge?.dashed || isDashedKind ? "5 4" : undefined,
        opacity: dimmed ? 0.18 : 1,
      },
      markerEnd: {
        type: MarkerType.ArrowClosed,
        width: 14,
        height: 14,
        color: stroke,
      },
    }
  })

  return {
    nodes,
    edges,
    columnCounts: [
      columns[0].length,
      columns[1].length,
      columns[2].length,
      columns[3].length,
      columns[4].length,
    ],
  }
}

function collectFocusSubgraph(
  focusedNodeId: string | null,
  visibleIdSet: Set<string>,
  edges: RawFlowEdge[],
) {
  const focusNeighbors = new Set<string>()
  const focusEdgeIds = new Set<string>()
  if (!focusedNodeId || !visibleIdSet.has(focusedNodeId)) {
    return { focusNeighbors, focusEdgeIds }
  }

  focusNeighbors.add(focusedNodeId)
  const upQueue = [focusedNodeId]
  while (upQueue.length > 0) {
    const cur = upQueue.shift()!
    for (const e of edges) {
      if (e.target === cur) {
        focusEdgeIds.add(e.id)
        if (!focusNeighbors.has(e.source)) {
          focusNeighbors.add(e.source)
          upQueue.push(e.source)
        }
      }
    }
  }
  const downQueue = [focusedNodeId]
  while (downQueue.length > 0) {
    const cur = downQueue.shift()!
    for (const e of edges) {
      if (e.source === cur) {
        focusEdgeIds.add(e.id)
        if (!focusNeighbors.has(e.target)) {
          focusNeighbors.add(e.target)
          downQueue.push(e.target)
        }
      }
    }
  }
  return { focusNeighbors, focusEdgeIds }
}

function averageParentRow(
  nodeId: string,
  incomingSources: Map<string, string[]>,
  rowOrder: Map<string, number>,
): number {
  const parents = incomingSources.get(nodeId)
  if (!parents || parents.length === 0) return 9999
  let sum = 0
  let count = 0
  for (const src of parents) {
    const parentIdx = rowOrder.get(src)
    if (parentIdx !== undefined) {
      sum += parentIdx
      count++
    }
  }
  return count > 0 ? sum / count : 9999
}

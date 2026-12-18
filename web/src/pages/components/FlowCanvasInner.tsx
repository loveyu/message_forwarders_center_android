import { useEffect, useMemo, useState } from "react"
import { Background, Controls, MiniMap, ReactFlow, useReactFlow } from "@xyflow/react"
import { Empty, Tag } from "antd"
import type { ComponentItem, ComponentTopology, RuleTraceDetail } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { FlowComponentNode } from "./FlowComponentNode"
import { buildFlowGraph } from "./flowLayout"

const NODE_TYPES = { componentNode: FlowComponentNode }
const LANE_TITLES = ["入站 Link", "Input 输入", "Rule 规则", "Output 输出", "Queue / 出站 Link"]

interface FlowCanvasInnerProps {
  allItems: ComponentItem[]
  topology?: ComponentTopology
  matchedKeys: Set<string>
  hasActiveFilter: boolean
  traceDetail: RuleTraceDetail | null
  onlyTraceNodes: boolean
  onSelectComponent: (componentKey: string) => void
}

/** ReactFlow 拓扑画布主体（须位于 ReactFlowProvider 内部）。 */
export function FlowCanvasInner({
  allItems,
  topology,
  matchedKeys,
  hasActiveFilter,
  traceDetail,
  onlyTraceNodes,
  onSelectComponent,
}: FlowCanvasInnerProps) {
  const resolvedTheme = useAppStore((s) => s.resolvedTheme)
  const isDark = resolvedTheme === "dark"
  const { fitView } = useReactFlow()
  const [focusedNodeId, setFocusedNodeId] = useState<string | null>(null)

  const graph = useMemo(
    () =>
      buildFlowGraph({
        allItems,
        topology,
        matchedKeys,
        hasActiveFilter,
        traceDetail,
        onlyTraceNodes,
        focusedNodeId,
        isDark,
      }),
    [
      allItems,
      topology,
      matchedKeys,
      hasActiveFilter,
      traceDetail,
      onlyTraceNodes,
      focusedNodeId,
      isDark,
    ],
  )

  useEffect(() => {
    const timer = window.setTimeout(() => {
      void fitView({ padding: 0.16, duration: 240 })
    }, 30)
    return () => window.clearTimeout(timer)
  }, [fitView, traceDetail?.traceId, onlyTraceNodes, graph.nodes.length])

  if (graph.nodes.length === 0) {
    return (
      <div className="flex h-[360px] items-center justify-center md:h-[540px]">
        <Empty description="暂无可展示的组件拓扑（请先启动服务或加载配置）" />
      </div>
    )
  }

  return (
    <div className="relative h-[62vh] min-h-[380px] w-full overflow-hidden rounded-lg border border-black/10 md:h-[calc(100vh-300px)] md:min-h-[560px] dark:border-white/10">
      <div className="pointer-events-none absolute top-2 right-2 left-2 z-10 flex flex-wrap gap-1 sm:gap-1.5">
        {LANE_TITLES.map((title, idx) => (
          <Tag
            key={title}
            className="!m-0 bg-white/85 !px-1.5 text-[10px] sm:text-[11px] dark:bg-black/65"
          >
            {title}: {graph.columnCounts[idx]}
          </Tag>
        ))}
      </div>

      <ReactFlow
        nodes={graph.nodes}
        edges={graph.edges}
        nodeTypes={NODE_TYPES}
        style={{ colorScheme: isDark ? "dark" : "light" }}
        nodesDraggable={false}
        nodesConnectable={false}
        fitView
        minZoom={0.25}
        maxZoom={1.8}
        onNodeClick={(_, node) => {
          setFocusedNodeId(node.id)
          onSelectComponent(node.data.componentKey)
        }}
        onPaneClick={() => setFocusedNodeId(null)}
        proOptions={{ hideAttribution: true }}
      >
        <Background gap={20} size={1} />
        <Controls showInteractive={false} />
        <MiniMap zoomable pannable className="!hidden !h-24 !w-40 sm:!block" />
      </ReactFlow>
    </div>
  )
}

import { useEffect, useMemo, useState } from "react"
import {
  Background,
  Controls,
  MiniMap,
  ReactFlow,
  ReactFlowProvider,
  useReactFlow,
} from "@xyflow/react"
import "@xyflow/react/dist/style.css"
import { Alert, Button, Card, Empty, Select, Space, Switch, Tag, Tooltip, Typography } from "antd"
import {
  AimOutlined,
  CloseCircleOutlined,
  EyeOutlined,
  NodeIndexOutlined,
  ReloadOutlined,
} from "@ant-design/icons"
import { useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { ComponentItem, ComponentTopology, RuleTraceDetail } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { formatTraceTime, getTraceStatusMeta } from "@/pages/traces/traceHelpers"
import { TraceDetailDrawer } from "@/pages/traces/TraceDetailDrawer"
import { FlowComponentNode } from "./FlowComponentNode"
import { buildFlowGraph } from "./flowLayout"

const NODE_TYPES = { componentNode: FlowComponentNode }
const LANE_TITLES = ["入站 Link", "Input 输入", "Rule 规则", "Output 输出", "Queue / 出站 Link"]

interface ComponentsFlowViewProps {
  allItems: ComponentItem[]
  topology?: ComponentTopology
  matchedKeys: Set<string>
  hasActiveFilter: boolean
  activeTraceId: string | null
  traceDetail: RuleTraceDetail | null
  onChangeTraceId: (traceId: string | null) => void
  onSelectComponent: (componentKey: string) => void
}

function FlowCanvasInner({
  allItems,
  topology,
  matchedKeys,
  hasActiveFilter,
  traceDetail,
  onlyTraceNodes,
  onSelectComponent,
}: {
  allItems: ComponentItem[]
  topology?: ComponentTopology
  matchedKeys: Set<string>
  hasActiveFilter: boolean
  traceDetail: RuleTraceDetail | null
  onlyTraceNodes: boolean
  onSelectComponent: (componentKey: string) => void
}) {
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
    [allItems, topology, matchedKeys, hasActiveFilter, traceDetail, onlyTraceNodes, focusedNodeId, isDark],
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
          <Tag key={title} className="!m-0 bg-white/85 !px-1.5 text-[10px] sm:text-[11px] dark:bg-black/65">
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

export function ComponentsFlowView({
  allItems,
  topology,
  matchedKeys,
  hasActiveFilter,
  activeTraceId,
  traceDetail,
  onChangeTraceId,
  onSelectComponent,
}: ComponentsFlowViewProps) {
  const token = useAppStore((s) => s.token)
  const [onlyTraceNodes, setOnlyTraceNodes] = useState(true)
  const [drawerTraceId, setDrawerTraceId] = useState<string | null>(null)

  const recentTracesQ = useQuery({
    queryKey: ["traces", "flow-picker"],
    queryFn: () => debugApi.getTraces({ limit: 30 }),
    enabled: Boolean(token),
    refetchInterval: 5_000,
  })

  const recentItems = recentTracesQ.data?.items ?? []
  const traceMeta = traceDetail ? getTraceStatusMeta(traceDetail.status) : null

  return (
    <div className="space-y-2.5">
      <Card size="small">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex w-full flex-wrap items-center gap-2 sm:w-auto">
            <Space size={6}>
              <NodeIndexOutlined className="text-blue-500" />
              <Typography.Text strong className="text-xs">
                调用链叠加
              </Typography.Text>
            </Space>
            <Select
              allowClear
              showSearch
              optionFilterProp="searchText"
              placeholder="选择一条实时调用链叠加到流程图"
              value={activeTraceId ?? undefined}
              onChange={(v) => onChangeTraceId(v ?? null)}
              loading={recentTracesQ.isFetching}
              className="w-full sm:w-[340px]"
              options={recentItems.map((item) => {
                const m = getTraceStatusMeta(item.status)
                return {
                  value: item.traceId,
                  searchText: `${item.traceId} ${item.source} ${item.summary} ${item.ruleNames.join(" ")}`,
                  label: (
                    <div className="flex items-center justify-between gap-2 text-xs">
                      <span className="mono truncate">
                        [{m.label}] {item.source} · {item.summary || item.traceId}
                      </span>
                      <span className="mono shrink-0 text-[11px] opacity-55">
                        {formatTraceTime(item.createdAt).slice(6, 14)}
                      </span>
                    </div>
                  ),
                }
              })}
            />
            <Space size={6}>
              <Tooltip title="叠加最新一条调用链">
                <Button
                  size="small"
                  icon={<AimOutlined />}
                  disabled={recentItems.length === 0}
                  onClick={() => {
                    if (recentItems[0]) onChangeTraceId(recentItems[0].traceId)
                  }}
                >
                  最新一条
                </Button>
              </Tooltip>
              <Button
                size="small"
                icon={<ReloadOutlined />}
                loading={recentTracesQ.isFetching}
                onClick={() => void recentTracesQ.refetch()}
              />
            </Space>
          </div>

          <Space wrap size={10}>
            {activeTraceId && (
              <>
                <Space size={6}>
                  <Switch size="small" checked={onlyTraceNodes} onChange={setOnlyTraceNodes} />
                  <span className="text-xs">仅看本次链路</span>
                </Space>
                <Button
                  size="small"
                  icon={<EyeOutlined />}
                  onClick={() => setDrawerTraceId(activeTraceId)}
                >
                  完整链路详情
                </Button>
                <Button
                  size="small"
                  icon={<CloseCircleOutlined />}
                  onClick={() => onChangeTraceId(null)}
                >
                  退出叠加
                </Button>
              </>
            )}
          </Space>
        </div>

        {traceDetail && traceMeta && (
          <Alert
            className="!mt-2.5"
            type={
              traceDetail.status === "error"
                ? "error"
                : traceDetail.status === "skipped" || traceDetail.status === "partial"
                  ? "warning"
                  : "info"
            }
            showIcon
            title={
              <Space wrap size={6} className="text-xs">
                <Tag color={traceMeta.color} className="!m-0">
                  {traceMeta.label}
                </Tag>
                <span className="mono font-semibold">{traceDetail.source}</span>
                <span className="mono opacity-70">
                  #{traceDetail.traceId} · {formatTraceTime(traceDetail.createdAt)} ·{" "}
                  {traceDetail.elapsedMs}ms
                </span>
              </Space>
            }
            description={
              <div className="mono text-xs">
                {traceDetail.summary}（点击图中任意节点可同时查看该节点本次 Trace 与组件实时状态）
              </div>
            }
          />
        )}
      </Card>

      <ReactFlowProvider>
        <FlowCanvasInner
          allItems={allItems}
          topology={topology}
          matchedKeys={matchedKeys}
          hasActiveFilter={hasActiveFilter}
          traceDetail={traceDetail}
          onlyTraceNodes={onlyTraceNodes}
          onSelectComponent={onSelectComponent}
        />
      </ReactFlowProvider>

      <TraceDetailDrawer traceId={drawerTraceId} onClose={() => setDrawerTraceId(null)} />
    </div>
  )
}

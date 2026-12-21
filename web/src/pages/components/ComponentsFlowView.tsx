import { useState } from "react"
import { ReactFlowProvider } from "@xyflow/react"
import "@xyflow/react/dist/style.css"
import { Alert, Button, Card, Select, Space, Switch, Tag, Tooltip, Typography } from "antd"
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
import { FlowCanvasInner } from "./FlowCanvasInner"

interface ComponentsFlowViewProps {
  allItems: ComponentItem[]
  topology?: ComponentTopology
  matchedKeys: Set<string>
  hasActiveFilter: boolean
  autoRefresh: boolean
  activeTraceId: string | null
  traceDetail: RuleTraceDetail | null
  traceError?: unknown
  onChangeTraceId: (traceId: string | null) => void
  onSelectComponent: (componentKey: string) => void
}

export function ComponentsFlowView({
  allItems,
  topology,
  matchedKeys,
  hasActiveFilter,
  autoRefresh,
  activeTraceId,
  traceDetail,
  traceError,
  onChangeTraceId,
  onSelectComponent,
}: ComponentsFlowViewProps) {
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const [onlyTraceNodes, setOnlyTraceNodes] = useState(true)
  const [drawerTraceId, setDrawerTraceId] = useState<string | null>(null)

  const recentTracesQ = useQuery({
    queryKey: ["traces", "flow-picker"],
    queryFn: ({ signal }) => debugApi.getTraces({ limit: 30 }, { signal }),
    enabled: Boolean(token) && !authRequired,
    refetchInterval: autoRefresh && !authRequired ? 5_000 : false,
    retry: false,
  })

  const recentItems = recentTracesQ.data?.items ?? []
  const traceMeta = traceDetail ? getTraceStatusMeta(traceDetail.status) : null

  return (
    <div className="flex flex-col gap-2.5">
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

        {activeTraceId && Boolean(traceError) && (
          <Alert
            className="!mt-2.5"
            type="warning"
            showIcon
            title={`调用链 #${activeTraceId} 加载失败（可能已被清理或不存在）`}
            description={traceError instanceof Error ? traceError.message : "无法获取调用链详情"}
            action={
              <Button size="small" onClick={() => onChangeTraceId(null)}>
                退出叠加
              </Button>
            }
          />
        )}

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

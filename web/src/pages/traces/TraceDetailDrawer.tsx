import { Alert, Button, Descriptions, Space, Spin, Tabs, Tag, Typography } from "antd"
import {
  ApartmentOutlined,
  BugOutlined,
  UnorderedListOutlined,
} from "@ant-design/icons"
import { useQuery } from "@tanstack/react-query"
import { useNavigate } from "react-router"
import { CodeBlock } from "@/components/CodeBlock"
import { ResizableDrawer } from "@/components/ResizableDrawer"
import { RuleTraceViewer } from "@/components/RuleTraceViewer"
import { debugApi } from "@/core/api/endpoints"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"
import { formatBytes, formatTraceTime, getTraceStatusMeta } from "./traceHelpers"

interface TraceDetailDrawerProps {
  traceId: string | null
  onClose: () => void
}

export function TraceDetailDrawer({ traceId, onClose }: TraceDetailDrawerProps) {
  const navigate = useNavigate()
  const isMobile = useIsMobile()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const detailQ = useQuery({
    queryKey: ["trace-detail", traceId],
    queryFn: ({ signal }) => debugApi.getTraceDetail({ traceId: traceId! }, { signal }),
    enabled: Boolean(traceId && token && !authRequired),
  })

  const data = detailQ.data
  const detail = data?.detail
  const rules = detail?.rules ?? []
  const events = detail?.events ?? []
  const statusMeta = data ? getTraceStatusMeta(data.status) : null

  const jumpToRuleLab = () => {
    if (!data || !detail) return
    onClose()
    navigate("/rule-lab", {
      state: {
        source: data.source,
        data: detail.inputPreview ?? "",
        headers: detail.inputHeaders ?? {},
      },
    })
  }

  const jumpToFlow = () => {
    if (!data) return
    onClose()
    navigate(`/components?view=flow&traceId=${encodeURIComponent(data.traceId)}`)
  }

  const jumpToLogs = () => {
    if (!data) return
    const q = data.ruleNames[0] || data.source
    onClose()
    navigate(`/logs?tag=RULE&q=${encodeURIComponent(q)}`)
  }

  return (
    <ResizableDrawer
      storageKey="fg_trace_drawer_width"
      defaultWidth={780}
      minWidth={520}
      open={Boolean(traceId)}
      onClose={onClose}
      title={
        data && statusMeta ? (
          <Space wrap size={8}>
            <Tag color={statusMeta.color} className="!m-0">
              {statusMeta.label}
            </Tag>
            <span className="mono font-semibold">{data.source}</span>
            <Typography.Text type="secondary" className="mono text-xs font-normal">
              #{data.traceId}
            </Typography.Text>
          </Space>
        ) : (
          "调用链详情"
        )
      }
      extra={
        !isMobile &&
        data && (
          <Space size={6}>
            <Button size="small" icon={<ApartmentOutlined />} onClick={jumpToFlow}>
              流程图查看
            </Button>
            <Button size="small" icon={<BugOutlined />} onClick={jumpToRuleLab}>
              调试台重放
            </Button>
            <Button size="small" icon={<UnorderedListOutlined />} onClick={jumpToLogs}>
              相关日志
            </Button>
          </Space>
        )
      }
    >
      {detailQ.isPending && (
        <div className="flex h-48 items-center justify-center">
          <Spin />
        </div>
      )}

      {detailQ.isError && (
        <Alert
          type="error"
          showIcon
          title="加载调用链详情失败"
          description={detailQ.error instanceof Error ? detailQ.error.message : "未知错误"}
        />
      )}

      {data && detail && (
        <div className="flex flex-col gap-4">
          {isMobile && (
            <Space wrap size={6}>
              <Button size="small" icon={<ApartmentOutlined />} onClick={jumpToFlow}>
                流程图查看
              </Button>
              <Button size="small" icon={<BugOutlined />} onClick={jumpToRuleLab}>
                调试台重放
              </Button>
              <Button size="small" icon={<UnorderedListOutlined />} onClick={jumpToLogs}>
                相关日志
              </Button>
            </Space>
          )}
          <Descriptions size="small" bordered column={{ xs: 1, sm: 2 }}>
            <Descriptions.Item label="触发时间">
              <span className="mono text-xs">{formatTraceTime(data.createdAt)}</span>
            </Descriptions.Item>
            <Descriptions.Item label="耗时 / 大小">
              <span className="mono text-xs">
                {data.elapsedMs}ms · {formatBytes(data.inputSize)}
              </span>
            </Descriptions.Item>
            <Descriptions.Item label="输入源 (Source)">
              <span className="mono text-xs">{data.source}</span>
            </Descriptions.Item>
            <Descriptions.Item label="触发类型">
              <Tag className="!m-0">{data.triggerType}</Tag>
            </Descriptions.Item>
            <Descriptions.Item label="结果摘要" span={2}>
              <span className="mono text-xs break-all">{data.summary || "-"}</span>
            </Descriptions.Item>
          </Descriptions>

          {detail.truncated && (
            <Alert
              type="warning"
              showIcon
              title="调用链详情已截断"
              description={`原始详情长度 ${formatBytes(detail.originalDetailLength ?? 0)} 超出落盘 256 KB 上限，后端仅保留摘要信息，未保存完整 Pipeline 步骤。`}
            />
          )}

          <Tabs
            size="small"
            items={[
              {
                key: "pipeline",
                label: `Pipeline 链路 (${rules.length})`,
                children: (
                  <RuleTraceViewer
                    rules={rules}
                    emptyText={
                      detail.truncated
                        ? "详情超过 256 KB 已被截断，未保留 Pipeline 步骤"
                        : data.summary || "未进入规则管道"
                    }
                  />
                ),
              },
              {
                key: "events",
                label: `时间线事件 (${events.length})`,
                children:
                  events.length === 0 ? (
                    <Typography.Text type="secondary" className="text-xs">
                      暂无时间线事件
                    </Typography.Text>
                  ) : (
                    <div className="flex flex-col gap-1.5">
                      {events.map((ev, idx) => (
                        <div
                          key={`${ev.atMs}-${idx}`}
                          className="flex flex-wrap items-start gap-2 rounded border border-black/10 px-2.5 py-1.5 text-xs dark:border-white/10"
                        >
                          <span className="mono shrink-0 text-[11px] opacity-60">
                            {formatTraceTime(ev.atMs)}
                          </span>
                          <Tag color="blue" className="!m-0">
                            {ev.stage}
                          </Tag>
                          <Tag className="!m-0">{ev.status}</Tag>
                          {ev.ruleName && <span className="mono font-medium">{ev.ruleName}</span>}
                          {ev.target && <span className="mono text-emerald-600 dark:text-emerald-400">→ {ev.target}</span>}
                          {ev.detail && (
                            <span className="mono break-all opacity-80">{ev.detail}</span>
                          )}
                        </div>
                      ))}
                    </div>
                  ),
              },
              {
                key: "input",
                label: "原始输入 & Headers",
                children: (
                  <div className="flex flex-col gap-3">
                    <CodeBlock
                      value={detail.inputPreview}
                      language="auto"
                      title={`Payload (${formatBytes(data.inputSize)})`}
                      maxHeight="360px"
                      emptyText="(空内容)"
                    />
                    <CodeBlock
                      value={detail.inputHeaders ?? {}}
                      language="json"
                      title="Headers"
                      maxHeight="260px"
                    />
                  </div>
                ),
              },
            ]}
          />
        </div>
      )}
    </ResizableDrawer>
  )
}

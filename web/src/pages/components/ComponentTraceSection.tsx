import { Card, Space, Tag, Typography } from "antd"
import { RuleTraceViewer } from "@/components/RuleTraceViewer"
import type { ComponentItem, RuleTraceDetail } from "@/core/api/types"
import { formatBytes, getOutputStatusMeta, getTraceStatusMeta } from "@/pages/traces/traceHelpers"

interface ComponentTraceSectionProps {
  item: ComponentItem
  traceDetail: RuleTraceDetail
}

/** 在组件详情抽屉顶部展示当前组件在已叠加 Trace 中的实际执行情况。 */
export function ComponentTraceSection({ item, traceDetail }: ComponentTraceSectionProps) {
  const detail = traceDetail.detail

  if (item.type === "RULE") {
    const matchedRules = detail.rules.filter((r) => r.ruleName === item.id || r.ruleName === item.name)
    if (matchedRules.length === 0) return null
    return (
      <Card
        size="small"
        title={
          <Space size={6}>
            <span>本次调用链执行 (#{traceDetail.traceId})</span>
            <Tag color={getTraceStatusMeta(traceDetail.status).color} className="!m-0">
              {getTraceStatusMeta(traceDetail.status).label}
            </Tag>
          </Space>
        }
      >
        <RuleTraceViewer rules={matchedRules} />
      </Card>
    )
  }

  if (item.type === "OUTPUT") {
    const outputRecords = detail.rules.flatMap((rule) =>
      rule.steps.flatMap((step) =>
        step.outputs
          .filter((o) => o.name === item.id || o.name === item.name)
          .map((out) => ({ ruleName: rule.ruleName, stepIndex: step.stepIndex, out })),
      ),
    )
    if (outputRecords.length === 0) return null
    return (
      <Card size="small" title={`本次调用链输出记录 (#${traceDetail.traceId})`}>
        <div className="space-y-2 text-xs">
          {outputRecords.map(({ ruleName, stepIndex, out }, idx) => {
            const meta = getOutputStatusMeta(out.status)
            return (
              <div
                key={`${ruleName}-${stepIndex}-${idx}`}
                className="rounded border border-black/10 p-2 dark:border-white/10"
              >
                <div className="flex flex-wrap items-center justify-between gap-1.5">
                  <Space size={6}>
                    <Tag color="gold" className="mono !m-0">
                      {ruleName} · Step #{stepIndex + 1}
                    </Tag>
                    {out.queueName && (
                      <Tag color="purple" className="!m-0">
                        queue: {out.queueName}
                      </Tag>
                    )}
                  </Space>
                  <Tag color={meta.color} className="!m-0">
                    {meta.label} ({out.status})
                  </Tag>
                </div>
                {out.reason && (
                  <div className="mt-1.5 rounded bg-amber-500/12 px-2 py-1 text-amber-700 dark:text-amber-300">
                    原因：{out.reason}
                  </div>
                )}
                {out.dataPreview && (
                  <pre className="mono mt-1.5 mb-0 max-h-40 overflow-auto rounded bg-black/5 p-1.5 text-[11px] whitespace-pre-wrap break-all dark:bg-white/5">
                    {out.dataPreview}
                  </pre>
                )}
              </div>
            )
          })}
        </div>
      </Card>
    )
  }

  // Input 节点：匹配 source 展示本次输入内容
  const isSourceMatch =
    item.name === traceDetail.source ||
    item.id === traceDetail.source ||
    item.id.startsWith(`${traceDetail.source}@`)
  if (isSourceMatch) {
    return (
      <Card
        size="small"
        title={`本次调用链输入 (#${traceDetail.traceId} · ${formatBytes(traceDetail.inputSize)})`}
      >
        <Typography.Paragraph className="mono !mb-1 text-xs" type="secondary">
          摘要：{traceDetail.summary || "-"}
        </Typography.Paragraph>
        <pre className="mono m-0 max-h-44 overflow-auto rounded bg-black/5 p-2 text-[11px] whitespace-pre-wrap break-all dark:bg-white/5">
          {detail.inputPreview || "(空内容)"}
        </pre>
      </Card>
    )
  }

  return null
}

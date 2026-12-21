import { Card, Space, Tag, Typography } from "antd"
import { CodeBlock } from "@/components/CodeBlock"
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
  const rules = detail?.rules ?? []

  if (item.type === "RULE") {
    const matchedRules = rules.filter((r) => r.ruleName === item.id || r.ruleName === item.name)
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
    const outputRecords = rules.flatMap((rule) =>
      rule.steps.flatMap((step) =>
        step.outputs
          .filter((o) => o.name === item.id || o.name === item.name)
          .map((out) => ({ ruleName: rule.ruleName, stepIndex: step.stepIndex, out })),
      ),
    )
    if (outputRecords.length === 0) return null
    return (
      <Card size="small" title={`本次调用链输出记录 (#${traceDetail.traceId})`}>
        <div className="flex flex-col gap-2 text-xs">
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
                  <CodeBlock
                    value={out.dataPreview}
                    language="auto"
                    title="输出数据预览"
                    compact
                    maxHeight="200px"
                    className="mt-1.5"
                  />
                )}
                {out.headers && Object.keys(out.headers).length > 0 && (
                  <CodeBlock
                    value={out.headers}
                    language="json"
                    title="输出 Headers"
                    compact
                    maxHeight="160px"
                    className="mt-1.5"
                  />
                )}
              </div>
            )
          })}
        </div>
      </Card>
    )
  }

  // 仅对 Input 类节点匹配 source 展示本次输入内容，避免同名 LINK / QUEUE 误展示
  if (item.type === "LINK" || item.type === "QUEUE") return null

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
        <div className="flex flex-col gap-2">
          <CodeBlock
            value={detail.inputPreview}
            language="auto"
            title="Payload"
            compact
            maxHeight="220px"
            emptyText="(空内容)"
          />
          {detail.inputHeaders && Object.keys(detail.inputHeaders).length > 0 && (
            <CodeBlock
              value={detail.inputHeaders}
              language="json"
              title="Headers"
              compact
              maxHeight="180px"
            />
          )}
        </div>
      </Card>
    )
  }

  return null
}

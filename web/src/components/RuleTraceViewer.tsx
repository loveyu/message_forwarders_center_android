import { Alert, Card, Collapse, Space, Tag, Typography } from "antd"
import { CodeBlock } from "@/components/CodeBlock"
import type { RuleTraceItem } from "@/core/api/types"
import { getOutputStatusMeta } from "@/pages/traces/traceHelpers"

interface RuleTraceViewerProps {
  rules: RuleTraceItem[]
  emptyText?: string
  defaultExpandAll?: boolean
}

const STAGES = ["call", "decode", "detect", "enrich", "filter", "transform"] as const

/** 通用规则 Pipeline 执行链视图，供规则调试台、调用链抽屉与流程图节点详情共用。 */
export function RuleTraceViewer({
  rules,
  emptyText = "未匹配到任何规则",
  defaultExpandAll = true,
}: RuleTraceViewerProps) {
  if (rules.length === 0) {
    return <Alert type="warning" showIcon title={emptyText} />
  }

  const collapseKey = rules.map((r) => r.ruleName).join("\0")

  return (
    <Collapse
      key={collapseKey}
      defaultActiveKey={defaultExpandAll ? rules.map((r) => r.ruleName) : [rules[0].ruleName]}
      items={rules.map((rule) => ({
        key: rule.ruleName,
        label: (
          <Space wrap size={6}>
            <span className="mono font-medium">{rule.ruleName}</span>
            <Tag className="!m-0">{rule.stepCount} steps</Tag>
            {rule.error && (
              <Tag color="error" className="!m-0">
                Error
              </Tag>
            )}
          </Space>
        ),
        children: (
          <div className="flex flex-col gap-2 text-xs">
            {rule.error && <Alert type="error" showIcon title={rule.error} />}
            {rule.steps.map((step) => (
              <Card
                key={step.stepIndex}
                size="small"
                title={
                  <Space size={6}>
                    <span>Step #{step.stepIndex + 1}</span>
                    {step.skipped && <Tag color="default">Skipped</Tag>}
                    {step.breakTriggered && <Tag color="orange">Break</Tag>}
                  </Space>
                }
              >
                <div className="flex flex-col gap-2">
                  {STAGES.map((stage) =>
                    step[stage] ? (
                      <CodeBlock
                        key={stage}
                        value={step[stage]}
                        language="json"
                        title={
                          <Tag color="geekblue" className="!m-0">
                            {stage}
                          </Tag>
                        }
                        compact
                        maxHeight="280px"
                      />
                    ) : null,
                  )}

                  {step.outputs.length > 0 && (
                    <div className="flex flex-col gap-1.5">
                      <Tag color="green" className="self-start">
                        outputs ({step.outputs.length})
                      </Tag>
                      {step.outputs.map((out, idx) => {
                        const meta = getOutputStatusMeta(out.status)
                        return (
                          <div
                            key={`${out.name}-${idx}`}
                            className="rounded border border-black/10 p-2 dark:border-white/10"
                          >
                            <div className="flex flex-wrap items-center justify-between gap-1.5">
                              <Space wrap size={6}>
                                <span className="mono font-semibold">{out.name}</span>
                                {out.type && <Tag className="!m-0">{out.type}</Tag>}
                                {out.queueName && (
                                  <Tag color="purple" className="!m-0">
                                    queue: {out.queueName}
                                  </Tag>
                                )}
                              </Space>
                              <Space size={6}>
                                {out.elapsedMs != null && (
                                  <Typography.Text type="secondary" className="mono text-[11px]">
                                    {out.elapsedMs}ms
                                  </Typography.Text>
                                )}
                                <Tag color={meta.color} className="!m-0">
                                  {meta.label} ({out.status})
                                </Tag>
                              </Space>
                            </div>
                            {out.reason && (
                              <div className="mt-1 rounded bg-amber-500/10 px-2 py-1 text-[11px] text-amber-700 dark:text-amber-300">
                                原因：{out.reason}
                              </div>
                            )}
                            {out.dataPreview !== undefined && out.dataPreview !== "" && (
                              <CodeBlock
                                value={out.dataPreview}
                                language="auto"
                                title="输出数据预览"
                                compact
                                maxHeight="220px"
                                className="mt-1.5"
                              />
                            )}
                            {out.headers && Object.keys(out.headers).length > 0 && (
                              <CodeBlock
                                value={out.headers}
                                language="json"
                                title="输出 Headers"
                                compact
                                maxHeight="180px"
                                className="mt-1.5"
                              />
                            )}
                          </div>
                        )
                      })}
                    </div>
                  )}
                </div>
              </Card>
            ))}
          </div>
        ),
      }))}
    />
  )
}

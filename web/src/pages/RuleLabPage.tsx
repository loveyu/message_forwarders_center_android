import { useState } from "react"
import { useLocation } from "react-router"
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Checkbox,
  Col,
  Collapse,
  Input,
  Row,
  Space,
  Switch,
  Tag,
  Typography,
} from "antd"
import { BugOutlined, WifiOutlined } from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { CodeEditor } from "@/components/CodeEditor"
import { debugApi } from "@/core/api/endpoints"
import type { InjectTraceData, NetworkData } from "@/core/api/types"

interface RuleLabLocationState {
  source?: string
  data?: string
}

export default function RuleLabPage() {
  const { message } = AntdApp.useApp()
  const location = useLocation()
  const initialState = (location.state as RuleLabLocationState | null) ?? null

  // 消息注入参数
  const [source, setSource] = useState(initialState?.source || "http_in")
  const [ruleName, setRuleName] = useState("")
  const [payloadText, setPayloadText] = useState(
    initialState?.data || '{\n  "title": "测试消息",\n  "level": "info"\n}',
  )
  const [headersText, setHeadersText] = useState("{}")
  const [dryRun, setDryRun] = useState(true)
  const [executeCalls, setExecuteCalls] = useState(false)
  const [useTempYaml, setUseTempYaml] = useState(false)
  const [tempYaml, setTempYaml] = useState("")
  const [traceResult, setTraceResult] = useState<InjectTraceData | null>(null)

  // 网络条件测试
  const [whenCond, setWhenCond] = useState("network=wifi")
  const [denyCond, setDenyCond] = useState("")
  const [netEvalResult, setNetEvalResult] = useState<NetworkData | null>(null)

  const injectMutation = useMutation({
    mutationFn: () => {
      let headers: Record<string, string> | undefined
      if (headersText.trim() && headersText.trim() !== "{}") {
        headers = JSON.parse(headersText) as Record<string, string>
      }
      return debugApi.inject({
        source: source.trim() || undefined,
        ruleName: ruleName.trim() || undefined,
        data: payloadText,
        headers,
        dryRun,
        executeCalls,
        yaml: useTempYaml && tempYaml.trim() ? tempYaml : undefined,
      })
    },
    onSuccess: (res) => {
      setTraceResult(res)
      message.success(`规则演练完成：命中 ${res.matchedRuleCount} 条规则 (${res.elapsedMs}ms)`)
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "注入失败"),
  })

  const netEvalMutation = useMutation({
    mutationFn: () =>
      debugApi.getNetwork({
        refresh: true,
        when: whenCond.trim() || undefined,
        deny: denyCond.trim() || undefined,
      }),
    onSuccess: (res) => setNetEvalResult(res),
    onError: (err) => message.error(err instanceof Error ? err.message : "网络条件检测失败"),
  })

  return (
    <div className="space-y-4">
      <Typography.Title level={4} className="!mb-0">
        规则调试台 & 条件测试
      </Typography.Title>

      <Row gutter={[12, 12]}>
        <Col xs={24} lg={11}>
          <Card size="small" title="消息注入 (POST /api/debug/inject)">
            <div className="space-y-3">
              <Row gutter={8}>
                <Col span={12}>
                  <div className="mb-1 text-xs opacity-70">Input Source</div>
                  <Input
                    value={source}
                    onChange={(e) => setSource(e.target.value)}
                    placeholder="如 http_in / sms"
                  />
                </Col>
                <Col span={12}>
                  <div className="mb-1 text-xs opacity-70">指定 Rule Name（可选）</div>
                  <Input
                    value={ruleName}
                    onChange={(e) => setRuleName(e.target.value)}
                    placeholder="留空则按 source 匹配"
                  />
                </Col>
              </Row>

              <div>
                <div className="mb-1 text-xs opacity-70">消息体 (Data / JSON)</div>
                <CodeEditor
                  value={payloadText}
                  onChange={setPayloadText}
                  language="json"
                  height="160px"
                />
              </div>

              <div>
                <div className="mb-1 text-xs opacity-70">Headers (JSON 对象)</div>
                <Input.TextArea
                  rows={2}
                  className="mono text-xs"
                  value={headersText}
                  onChange={(e) => setHeadersText(e.target.value)}
                />
              </div>

              <Space wrap>
                <Checkbox checked={dryRun} onChange={(e) => setDryRun(e.target.checked)}>
                  Dry-Run（不真实发送 Output）
                </Checkbox>
                <Checkbox checked={executeCalls} onChange={(e) => setExecuteCalls(e.target.checked)}>
                  允许执行 HTTP Call
                </Checkbox>
                <Space size={6}>
                  <Switch size="small" checked={useTempYaml} onChange={setUseTempYaml} />
                  <span className="text-xs">离线临时 YAML</span>
                </Space>
              </Space>

              {useTempYaml && (
                <CodeEditor
                  value={tempYaml}
                  onChange={setTempYaml}
                  language="yaml"
                  height="180px"
                  placeholder="粘贴用于离线演练的完整 YAML..."
                />
              )}

              <Button
                type="primary"
                icon={<BugOutlined />}
                loading={injectMutation.isPending}
                onClick={() => injectMutation.mutate()}
                block
              >
                执行规则追踪
              </Button>
            </div>
          </Card>
        </Col>

        <Col xs={24} lg={13}>
          <Card size="small" title="Pipeline 追踪结果">
            {!traceResult ? (
              <Typography.Text type="secondary" className="text-xs">
                点击左侧「执行规则追踪」后在此查看每条规则与每个 Step 的详细输入输出。
              </Typography.Text>
            ) : (
              <div className="space-y-3">
                <Space wrap>
                  <Tag color="blue">Source: {traceResult.source || "-"}</Tag>
                  <Tag color={traceResult.dryRun ? "green" : "volcano"}>
                    {traceResult.dryRun ? "Dry-Run" : "真实发送"}
                  </Tag>
                  {traceResult.temporaryConfig && <Tag color="purple">离线临时 YAML</Tag>}
                  <Tag>命中规则: {traceResult.matchedRuleCount}</Tag>
                  <Tag>耗时: {traceResult.elapsedMs}ms</Tag>
                </Space>

                {traceResult.rules.length === 0 ? (
                  <Alert type="warning" showIcon message="未匹配到任何规则" />
                ) : (
                  <Collapse
                    defaultActiveKey={traceResult.rules.map((r) => r.ruleName)}
                    items={traceResult.rules.map((rule) => ({
                      key: rule.ruleName,
                      label: (
                        <Space>
                          <span className="font-medium">{rule.ruleName}</span>
                          <Tag>{rule.stepCount} steps</Tag>
                          {rule.error && <Tag color="error">Error</Tag>}
                        </Space>
                      ),
                      children: (
                        <div className="space-y-2 text-xs">
                          {rule.error && <Alert type="error" message={rule.error} />}
                          {rule.steps.map((step) => (
                            <Card
                              key={step.stepIndex}
                              size="small"
                              title={
                                <Space size={6}>
                                  <span>Step #{step.stepIndex}</span>
                                  {step.skipped && <Tag color="default">Skipped</Tag>}
                                  {step.breakTriggered && <Tag color="orange">Break</Tag>}
                                </Space>
                              }
                            >
                              <div className="space-y-1.5">
                                {(["call", "decode", "detect", "enrich", "filter", "transform"] as const).map(
                                  (stage) =>
                                    step[stage] ? (
                                      <div key={stage}>
                                        <Tag color="geekblue">{stage}</Tag>
                                        <pre className="mono mt-1 mb-0 overflow-x-auto rounded bg-black/5 p-1.5 text-[11px] dark:bg-white/5">
                                          {JSON.stringify(step[stage], null, 2)}
                                        </pre>
                                      </div>
                                    ) : null,
                                )}
                                {step.outputs.length > 0 && (
                                  <div>
                                    <Tag color="green">outputs ({step.outputs.length})</Tag>
                                    <pre className="mono mt-1 mb-0 overflow-x-auto rounded bg-black/5 p-1.5 text-[11px] dark:bg-white/5">
                                      {JSON.stringify(step.outputs, null, 2)}
                                    </pre>
                                  </div>
                                )}
                              </div>
                            </Card>
                          ))}
                        </div>
                      ),
                    }))}
                  />
                )}
              </div>
            )}
          </Card>
        </Col>
      </Row>

      <Card size="small" title="网络条件表达式测试 (when / deny)">
        <Space wrap className="mb-3 w-full">
          <Input
            addonBefore="when"
            value={whenCond}
            onChange={(e) => setWhenCond(e.target.value)}
            placeholder='如 network=wifi && ssid="Office"'
            style={{ width: 320 }}
          />
          <Input
            addonBefore="deny"
            value={denyCond}
            onChange={(e) => setDenyCond(e.target.value)}
            placeholder="可选排除条件"
            style={{ width: 260 }}
          />
          <Button
            icon={<WifiOutlined />}
            loading={netEvalMutation.isPending}
            onClick={() => netEvalMutation.mutate()}
          >
            实时求值
          </Button>
        </Space>
        {netEvalResult?.evaluation && (
          <Alert
            type={netEvalResult.evaluation.enabled ? "success" : "warning"}
            showIcon
            message={`求值结果：${netEvalResult.evaluation.enabled ? "允许启用 (true)" : "不满足条件 (false)"}`}
            description={
              <div className="mono text-xs">
                <div>当前网络: {netEvalResult.networkType ?? "无"} / SSID: {netEvalResult.ssid ?? "-"}</div>
                {netEvalResult.evaluation.reason && <div>原因: {netEvalResult.evaluation.reason}</div>}
                <div>详情: {netEvalResult.evaluation.detail}</div>
              </div>
            }
          />
        )}
      </Card>
    </div>
  )
}

import { useState } from "react"
import { useLocation } from "react-router"
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Checkbox,
  Col,
  Input,
  Popconfirm,
  Row,
  Space,
  Switch,
  Tag,
  Typography,
} from "antd"
import { BugOutlined, WifiOutlined } from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { CodeEditor } from "@/components/CodeEditor"
import { RuleTraceViewer } from "@/components/RuleTraceViewer"
import { debugApi } from "@/core/api/endpoints"
import type { InjectTraceData, NetworkData } from "@/core/api/types"

interface RuleLabLocationState {
  source?: string
  data?: string
  headers?: Record<string, string>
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
  const [headersText, setHeadersText] = useState(() =>
    initialState?.headers && Object.keys(initialState.headers).length > 0
      ? JSON.stringify(initialState.headers, null, 2)
      : "{}",
  )
  const [dryRun, setDryRun] = useState(true)
  const [executeCalls, setExecuteCalls] = useState(false)
  const [useTempYaml, setUseTempYaml] = useState(false)
  const [tempYaml, setTempYaml] = useState("")
  const [traceResult, setTraceResult] = useState<InjectTraceData | null>(null)

  // 网络条件测试
  const [whenCond, setWhenCond] = useState("network=wifi")
  const [denyCond, setDenyCond] = useState("")
  const [netEvalResult, setNetEvalResult] = useState<NetworkData | null>(null)

  const hasTempYaml = useTempYaml && Boolean(tempYaml.trim())

  const injectMutation = useMutation({
    mutationFn: () => {
      if (useTempYaml && !tempYaml.trim()) {
        throw new Error("已开启离线临时 YAML，请先粘贴 YAML 配置")
      }
      let headers: Record<string, string> | undefined
      const trimmedHeaders = headersText.trim()
      if (trimmedHeaders && trimmedHeaders !== "{}") {
        let parsed: unknown
        try {
          parsed = JSON.parse(trimmedHeaders)
        } catch {
          throw new Error("Headers 必须是合法的 JSON 对象")
        }
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
          throw new Error("Headers 必须是 JSON 对象（键值对）")
        }
        headers = parsed as Record<string, string>
      }
      return debugApi.inject({
        source: source.trim() || undefined,
        ruleName: ruleName.trim() || undefined,
        data: payloadText,
        headers,
        dryRun,
        executeCalls,
        yaml: hasTempYaml ? tempYaml : undefined,
      })
    },
    onSuccess: (res) => {
      setTraceResult(res)
      if (res.droppedByInputPlugin) {
        message.warning("消息已被前置 Input 插件丢弃")
      } else {
        message.success(`规则演练完成：命中 ${res.matchedRuleCount ?? 0} 条规则 (${res.elapsedMs ?? 0}ms)`)
      }
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "注入失败"),
  })

  const netEvalMutation = useMutation({
    mutationFn: () => {
      const when = whenCond.trim() || undefined
      const deny = denyCond.trim() || undefined
      if (!when && !deny) {
        throw new Error("请至少输入 when 或 deny 条件")
      }
      return debugApi.getNetwork({
        refresh: true,
        when,
        deny,
      })
    },
    onSuccess: (res) => setNetEvalResult(res),
    onError: (err) => message.error(err instanceof Error ? err.message : "网络条件检测失败"),
  })

  return (
    <div className="flex flex-col gap-4">
      <Typography.Title level={4} className="!mb-0">
        规则调试台 & 条件测试
      </Typography.Title>

      <Row gutter={[12, 12]}>
        <Col xs={24} lg={11}>
          <Card size="small" title="消息注入 (POST /api/debug/inject)">
            <div className="flex flex-col gap-3">
              <Row gutter={[8, 8]}>
                <Col xs={24} sm={12}>
                  <div className="mb-1 text-xs opacity-70">Input Source</div>
                  <Input
                    value={source}
                    onChange={(e) => setSource(e.target.value)}
                    placeholder="如 http_in / sms"
                  />
                </Col>
                <Col xs={24} sm={12}>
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
                  showToolbar
                  defaultWrap
                />
              </div>

              <div>
                <div className="mb-1 text-xs opacity-70">Headers (JSON 对象)</div>
                <CodeEditor
                  value={headersText}
                  onChange={setHeadersText}
                  language="json"
                  height="110px"
                  showToolbar
                  defaultWrap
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
                  showToolbar
                  placeholder="粘贴用于离线演练的完整 YAML..."
                />
              )}

              {!dryRun && !hasTempYaml ? (
                <Popconfirm
                  title="当前已关闭 Dry-Run，将向目标 Output 真实发送消息，确认执行？"
                  onConfirm={() => injectMutation.mutate()}
                >
                  <Button
                    type="primary"
                    danger
                    icon={<BugOutlined />}
                    loading={injectMutation.isPending}
                    block
                  >
                    执行规则追踪（真实发送）
                  </Button>
                </Popconfirm>
              ) : (
                <Button
                  type="primary"
                  icon={<BugOutlined />}
                  loading={injectMutation.isPending}
                  onClick={() => injectMutation.mutate()}
                  block
                >
                  执行规则追踪
                </Button>
              )}
            </div>
          </Card>
        </Col>

        <Col xs={24} lg={13}>
          <Card size="small" title="Pipeline 追踪结果">
            {!traceResult ? (
              <Typography.Text type="secondary" className="text-xs">
                点击「执行规则追踪」后在此查看每条规则与每个 Step 的详细输入输出。
              </Typography.Text>
            ) : (
              <div className="flex flex-col gap-3">
                <Space wrap>
                  <Tag color="blue">Source: {traceResult.source || "-"}</Tag>
                  <Tag color={traceResult.dryRun ? "green" : "volcano"}>
                    {traceResult.dryRun ? "Dry-Run" : "真实发送"}
                  </Tag>
                  {traceResult.temporaryConfig && <Tag color="purple">离线临时 YAML</Tag>}
                  {traceResult.droppedByInputPlugin && <Tag color="warning">前置插件已丢弃</Tag>}
                  <Tag>命中规则: {traceResult.matchedRuleCount ?? 0}</Tag>
                  <Tag>耗时: {traceResult.elapsedMs ?? 0}ms</Tag>
                </Space>

                <RuleTraceViewer rules={traceResult.rules} />
              </div>
            )}
          </Card>
        </Col>
      </Row>

      <Card size="small" title="网络条件表达式测试 (when / deny)">
        <div className="mb-3 flex flex-wrap items-center gap-2">
          <Input
            addonBefore="when"
            value={whenCond}
            onChange={(e) => setWhenCond(e.target.value)}
            placeholder='如 network=wifi && ssid="Office"'
            className="w-full sm:w-[320px]"
          />
          <Input
            addonBefore="deny"
            value={denyCond}
            onChange={(e) => setDenyCond(e.target.value)}
            placeholder="可选排除条件"
            className="w-full sm:w-[260px]"
          />
          <Button
            icon={<WifiOutlined />}
            loading={netEvalMutation.isPending}
            onClick={() => netEvalMutation.mutate()}
          >
            实时求值
          </Button>
        </div>
        {netEvalResult?.evaluation && (
          <Alert
            type={netEvalResult.evaluation.enabled ? "success" : "warning"}
            showIcon
            title={`求值结果：${netEvalResult.evaluation.enabled ? "允许启用 (true)" : "不满足条件 (false)"}`}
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

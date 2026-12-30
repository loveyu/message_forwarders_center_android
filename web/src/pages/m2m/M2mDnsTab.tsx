import { useCallback, useEffect, useRef, useState } from "react"
import { useNavigate } from "react-router"
import { Alert, App as AntdApp, Button, Card, Input, Segmented, Space, Table, Tag, Typography } from "antd"
import { SearchOutlined } from "@ant-design/icons"
import { debugApi } from "@/core/api/endpoints"
import type { M2mDnsAnswer, M2mDnsQueryData } from "@/core/api/m2mRuntimeTypes"
import type { M2mEffectiveDnsData } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { M2mDnsRulesCard } from "./M2mDnsRulesCard"

interface M2mDnsTabProps {
  active?: boolean
  refreshKey?: number
}

const isAbortError = (err: unknown): boolean =>
  err instanceof DOMException && err.name === "AbortError"

/** DNS 主动查询、debug 日志快捷切换与 DNS 日志跳转 Tab。 */
export function M2mDnsTab({ active = true, refreshKey = 0 }: M2mDnsTabProps) {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const [domain, setDomain] = useState("example.com")
  const [recordType, setRecordType] = useState("A")
  const [querying, setQuerying] = useState(false)
  const [result, setResult] = useState<M2mDnsQueryData | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [logLevel, setLogLevel] = useState<string | null>(null)
  const [dnsConfig, setDnsConfig] = useState<M2mEffectiveDnsData | null>(null)
  const [metaLoading, setMetaLoading] = useState(false)
  const [metaError, setMetaError] = useState<string | null>(null)
  const [switchingLog, setSwitchingLog] = useState(false)

  const metaAbortRef = useRef<AbortController | null>(null)
  const queryAbortRef = useRef<AbortController | null>(null)
  const reqIdRef = useRef(0)

  const loadM2mMeta = useCallback(async () => {
    if (!token || authRequired) return
    metaAbortRef.current?.abort()
    const ctrl = new AbortController()
    metaAbortRef.current = ctrl
    setMetaLoading(true)
    setMetaError(null)
    try {
      const m2m = await debugApi.getM2m({ signal: ctrl.signal })
      if (metaAbortRef.current === ctrl) {
        setLogLevel(m2m.activeLogLevel ?? null)
        setDnsConfig(m2m.dns ?? null)
      }
    } catch (err) {
      if (!isAbortError(err) && metaAbortRef.current === ctrl) {
        setMetaError(err instanceof Error ? err.message : "读取 M2M 状态失败")
      }
    } finally {
      if (metaAbortRef.current === ctrl) setMetaLoading(false)
    }
  }, [token, authRequired])

  useEffect(() => {
    if (!active) return
    void loadM2mMeta()
    return () => {
      metaAbortRef.current?.abort()
    }
  }, [active, refreshKey, loadM2mMeta])

  useEffect(
    () => () => {
      metaAbortRef.current?.abort()
      queryAbortRef.current?.abort()
    },
    [],
  )

  const isDebug = logLevel === "debug"

  const handleQuery = async () => {
    const target = domain.trim()
    if (!target || querying) return
    queryAbortRef.current?.abort()
    const ctrl = new AbortController()
    queryAbortRef.current = ctrl
    const reqId = ++reqIdRef.current
    setQuerying(true)
    setError(null)
    try {
      const next = await debugApi.queryM2mDns(target, recordType, { signal: ctrl.signal })
      if (reqId === reqIdRef.current) setResult(next)
    } catch (err) {
      if (!isAbortError(err) && reqId === reqIdRef.current) {
        setResult(null)
        setError(err instanceof Error ? err.message : "DNS 查询失败")
      }
    } finally {
      if (reqId === reqIdRef.current) setQuerying(false)
    }
  }

  const handleSwitchLogLevel = async (level: "debug" | "info") => {
    setSwitchingLog(true)
    try {
      await debugApi.setM2mLogLevel(level)
      setLogLevel(level)
      message.success(`日志等级已热更新为 ${level}`)
    } catch (err) {
      message.error(err instanceof Error ? err.message : "切换日志等级失败")
    } finally {
      setSwitchingLog(false)
    }
  }

  return (
    <div className="flex flex-col gap-3">
      <Card size="small" title="DNS 解析日志开关">
        <Space direction="vertical" size={8} className="w-full">
          <Typography.Text type="secondary" className="text-xs">
            当前 m2m 日志等级：{" "}
            <Tag color={isDebug ? "blue" : "default"} className="!m-0">
              {logLevel ?? "未知"}
            </Tag>{" "}
            {isDebug
              ? "（mihomo 正在记录 [DNS] 解析结果）"
              : "（仅 debug 级别会打印具体 DNS 解析 IP）"}
          </Typography.Text>
          <Space wrap size={8}>
            {!isDebug ? (
              <Button
                size="small"
                type="primary"
                loading={switchingLog}
                onClick={() => handleSwitchLogLevel("debug")}
              >
                切换 debug
              </Button>
            ) : (
              <Button
                size="small"
                loading={switchingLog}
                onClick={() => handleSwitchLogLevel("info")}
              >
                切回 info
              </Button>
            )}
            <Button size="small" onClick={() => navigate("/logs")}>
              前往日志页
            </Button>
          </Space>
        </Space>
      </Card>

      <M2mDnsRulesCard
        dns={dnsConfig}
        loading={metaLoading}
        error={metaError}
        onRetry={() => void loadM2mMeta()}
      />

      <Card size="small" title="主动 DNS 查询">
        <Space wrap size={8} className="w-full">
          <Input
            style={{ width: 280, maxWidth: "100%" }}
            placeholder="输入域名，例如 example.com"
            value={domain}
            onChange={(e) => setDomain(e.target.value)}
            onPressEnter={() => void handleQuery()}
          />
          <Segmented
            value={recordType}
            onChange={(v) => setRecordType(String(v))}
            options={["A", "AAAA", "CNAME", "TXT"]}
          />
          <Button
            type="primary"
            icon={<SearchOutlined />}
            loading={querying}
            disabled={!domain.trim()}
            onClick={() => void handleQuery()}
          >
            查询
          </Button>
        </Space>
        {error && <Alert type="warning" showIcon message={error} className="mt-3" />}
        {result && (
          <div className="mt-3 flex flex-col gap-2">
            <Typography.Text type="secondary" className="text-xs">
              {result.questionName} ({result.questionType}) · Status={result.status} ·{" "}
              {result.answers.length} 条记录
            </Typography.Text>
            <Table<M2mDnsAnswer>
              size="small"
              rowKey={(a, idx) => `${a.name}:${a.type}:${a.data}:${idx}`}
              pagination={false}
              dataSource={result.answers}
              scroll={{ x: "max-content" }}
              columns={[
                { title: "名称", dataIndex: "name", key: "name" },
                { title: "类型", dataIndex: "type", key: "type", width: 80 },
                {
                  title: "TTL",
                  dataIndex: "ttl",
                  key: "ttl",
                  width: 90,
                  render: (v: number) => `${v}s`,
                },
                {
                  title: "结果",
                  dataIndex: "data",
                  key: "data",
                  render: (v: string) => <span className="mono">{v}</span>,
                },
              ]}
            />
          </div>
        )}
      </Card>
    </div>
  )
}

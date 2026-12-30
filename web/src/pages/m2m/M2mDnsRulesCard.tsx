import { Alert, Button, Card, Space, Spin, Table, Tag, Typography } from "antd"
import type { M2mDnsRuleStatus, M2mEffectiveDnsData } from "@/core/api/types"

interface MappingRow {
  domain: string
  targets: string
}

interface M2mDnsRulesCardProps {
  dns: M2mEffectiveDnsData | null
  loading?: boolean
  error?: string | null
  onRetry?: () => void
}

function toRows(map: Record<string, string[]>): MappingRow[] {
  return Object.entries(map).map(([domain, targets]) => ({
    domain,
    targets: targets.join(", "),
  }))
}

/** 展示当前网络命中的顶层 m2mDns 域名固定 IP、上游 DNS 与自动直连规则。 */
export function M2mDnsRulesCard({ dns, loading = false, error = null, onRetry }: M2mDnsRulesCardProps) {
  if (loading && !dns) {
    return (
      <Card size="small" title="域名解析覆盖 (m2mDns)">
        <div className="flex items-center gap-2 py-2">
          <Spin size="small" />
          <Typography.Text type="secondary" className="text-xs">
            正在读取 m2mDns 状态...
          </Typography.Text>
        </div>
      </Card>
    )
  }

  if (error && !dns) {
    return (
      <Card size="small" title="域名解析覆盖 (m2mDns)">
        <Alert
          type="warning"
          showIcon
          message={`读取 m2mDns 状态失败：${error}`}
          action={
            onRetry ? (
              <Button size="small" onClick={onRetry}>
                重试
              </Button>
            ) : undefined
          }
        />
      </Card>
    )
  }

  if (!dns || dns.configuredCount === 0) {
    return (
      <Card size="small" title="域名解析覆盖 (m2mDns)">
        <Typography.Text type="secondary" className="text-xs">
          未配置 m2mDns 规则。可在主配置 YAML 顶层按网络条件配置固定 IP（hosts）与指定上游 DNS（nameserverPolicy）。
        </Typography.Text>
      </Card>
    )
  }

  const hostRows = toRows(dns.hosts)
  const policyRows = toRows(dns.nameserverPolicy)

  return (
    <Card
      size="small"
      title="域名解析覆盖 (m2mDns)"
      loading={loading}
      extra={
        <Tag color={dns.matchedRuleCount > 0 ? "blue" : "default"} className="!m-0">
          命中 {dns.matchedRuleCount} / {dns.configuredCount}
        </Tag>
      }
    >
      <div className="flex flex-col gap-3">
        {error && (
          <Alert
            type="warning"
            showIcon
            message={`刷新 m2mDns 状态失败：${error}`}
            action={
              onRetry ? (
                <Button size="small" onClick={onRetry}>
                  重试
                </Button>
              ) : undefined
            }
          />
        )}
        {dns.outOfSync && (
          <Alert
            type="warning"
            showIcon
            message="当前网络命中的 m2mDns 规则已变化，将在网络稳定后自动重启核心生效。"
          />
        )}

        <Table<M2mDnsRuleStatus>
          size="small"
          rowKey={(r, idx) => `${r.name}:${idx}`}
          pagination={false}
          dataSource={dns.rules}
          scroll={{ x: "max-content" }}
          columns={[
            {
              title: "规则",
              dataIndex: "name",
              key: "name",
              render: (v: string, r: M2mDnsRuleStatus) => (
                <Space size={6}>
                  <span>{v}</span>
                  {r.direct && (
                    <Tag color="geekblue" className="!m-0">
                      DIRECT
                    </Tag>
                  )}
                </Space>
              ),
            },
            {
              title: "状态",
              dataIndex: "matched",
              key: "matched",
              width: 90,
              render: (matched: boolean) => (
                <Tag color={matched ? "green" : "default"} className="!m-0">
                  {matched ? "生效中" : "未命中"}
                </Tag>
              ),
            },
            {
              title: "匹配说明",
              dataIndex: "reason",
              key: "reason",
              render: (v: string | null) => (
                <Typography.Text type="secondary" className="text-xs">
                  {v ?? "-"}
                </Typography.Text>
              ),
            },
            {
              title: "条目",
              key: "counts",
              width: 140,
              render: (_, r: M2mDnsRuleStatus) =>
                `Hosts ${r.hostsCount} / DNS ${r.nameserverPolicyCount}`,
            },
          ]}
        />

        {hostRows.length > 0 && (
          <div className="flex flex-col gap-1">
            <Typography.Text strong className="text-xs">
              生效 Hosts ({hostRows.length})
            </Typography.Text>
            <Table<MappingRow>
              size="small"
              rowKey="domain"
              pagination={false}
              dataSource={hostRows}
              scroll={{ x: "max-content" }}
              columns={[
                { title: "域名", dataIndex: "domain", key: "domain", render: (v: string) => <span className="mono">{v}</span> },
                { title: "固定 IP", dataIndex: "targets", key: "targets", render: (v: string) => <span className="mono">{v}</span> },
              ]}
            />
          </div>
        )}

        {policyRows.length > 0 && (
          <div className="flex flex-col gap-1">
            <Typography.Text strong className="text-xs">
              生效上游 DNS ({policyRows.length})
            </Typography.Text>
            <Table<MappingRow>
              size="small"
              rowKey="domain"
              pagination={false}
              dataSource={policyRows}
              scroll={{ x: "max-content" }}
              columns={[
                { title: "域名模式", dataIndex: "domain", key: "domain", render: (v: string) => <span className="mono">{v}</span> },
                { title: "上游 DNS", dataIndex: "targets", key: "targets", render: (v: string) => <span className="mono">{v}</span> },
              ]}
            />
          </div>
        )}

        {dns.directRules.length > 0 && (
          <div className="flex flex-col gap-1">
            <Typography.Text strong className="text-xs">
              自动注入直连规则 ({dns.directRules.length})
            </Typography.Text>
            <Space wrap size={4}>
              {dns.directRules.map((rule) => (
                <Tag key={rule} className="mono !m-0">
                  {rule}
                </Tag>
              ))}
            </Space>
          </div>
        )}
      </div>
    </Card>
  )
}

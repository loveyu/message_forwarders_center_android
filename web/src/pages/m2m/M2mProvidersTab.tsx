import { useState } from "react"
import { App as AntdApp, Button, Card, Empty, Space, Table, Tag, Typography } from "antd"
import { ReloadOutlined, ThunderboltOutlined } from "@ant-design/icons"
import { debugApi } from "@/core/api/endpoints"
import type { M2mProvidersData, M2mProxyInfo } from "@/core/api/m2mRuntimeTypes"
import { delayColor, formatBytes } from "./format"

interface M2mProvidersTabProps {
  data: M2mProvidersData | null
  loading: boolean
  onRefresh: () => void
}

/** Provider 详情 Tab：支持展开查看节点状态、订阅流量、更新与健康检查。 */
export function M2mProvidersTab({ data, loading, onRefresh }: M2mProvidersTabProps) {
  const { message } = AntdApp.useApp()
  const [busyKey, setBusyKey] = useState<string | null>(null)
  const [testingNode, setTestingNode] = useState<string | null>(null)

  const handleUpdate = async (name: string, type: "Proxy" | "Rule") => {
    setBusyKey(`update:${name}`)
    try {
      await debugApi.updateM2mProvider(name, type)
      message.success(`已更新 ${name}`)
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "更新失败")
    } finally {
      setBusyKey(null)
    }
  }

  const handleHealthcheck = async (name: string) => {
    setBusyKey(`hc:${name}`)
    try {
      await debugApi.healthcheckM2mProvider(name)
      message.success(`${name} 健康检查完成`)
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "健康检查失败")
    } finally {
      setBusyKey(null)
    }
  }

  const handleTestNode = async (name: string) => {
    setTestingNode(name)
    try {
      const res = await debugApi.testM2mProxyDelay(name)
      message.success(`${name}: ${res.delay} ms`)
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "测速失败")
    } finally {
      setTestingNode(null)
    }
  }

  const providers = data?.providers ?? []
  if (!loading && providers.length === 0) {
    return <Empty description="暂无 Provider" />
  }

  return (
    <div className="flex flex-col gap-3">
      {providers.map((provider) => {
        const isProxy = provider.type === "Proxy"
        const aliveCount = provider.proxies.filter((p) => p.alive).length
        const sub = provider.subscriptionInfo
        return (
          <Card
            key={`${provider.type}:${provider.name}`}
            size="small"
            title={
              <Space wrap size={8}>
                <span>{provider.name}</span>
                <Tag color={isProxy ? "blue" : "default"}>{isProxy ? "代理" : "规则"}</Tag>
                <Tag className="!m-0">{provider.vehicleType}</Tag>
                <Typography.Text type="secondary" className="text-xs font-normal">
                  {isProxy
                    ? `${provider.proxyCount} 节点 (在线 ${aliveCount}/${provider.proxies.length})`
                    : `${provider.ruleCount} 规则`}
                </Typography.Text>
              </Space>
            }
            extra={
              <Space size={6}>
                {isProxy && (
                  <Button
                    size="small"
                    icon={<ThunderboltOutlined />}
                    loading={busyKey === `hc:${provider.name}`}
                    onClick={() => handleHealthcheck(provider.name)}
                  >
                    测速
                  </Button>
                )}
                <Button
                  size="small"
                  icon={<ReloadOutlined />}
                  loading={busyKey === `update:${provider.name}`}
                  onClick={() => handleUpdate(provider.name, provider.type)}
                >
                  更新
                </Button>
              </Space>
            }
          >
            {sub && sub.total > 0 && (
              <Typography.Text type="secondary" className="mb-2 block text-xs">
                订阅流量: {formatBytes(sub.upload + sub.download)} / {formatBytes(sub.total)}
                {sub.expire > 0 &&
                  ` · 到期 ${new Date(sub.expire * 1000).toLocaleDateString()}`}
              </Typography.Text>
            )}
            {isProxy && provider.proxies.length > 0 && (
              <Table<M2mProxyInfo>
                size="small"
                rowKey="name"
                pagination={false}
                scroll={{ x: "max-content" }}
                dataSource={provider.proxies}
                columns={[
                  {
                    title: "节点名称",
                    dataIndex: "name",
                    key: "name",
                  },
                  {
                    title: "协议",
                    dataIndex: "type",
                    key: "type",
                    width: 110,
                    render: (v: string) => <Tag className="!m-0">{v}</Tag>,
                  },
                  {
                    title: "状态 / 延迟",
                    key: "delay",
                    width: 120,
                    render: (_, row) => (
                      <Tag color={delayColor(row.lastDelay, row.alive)} className="mono !m-0">
                        {row.lastDelay != null
                          ? `${row.lastDelay} ms`
                          : row.alive
                            ? "-"
                            : "不可用"}
                      </Tag>
                    ),
                  },
                  {
                    title: "操作",
                    key: "action",
                    width: 80,
                    align: "right",
                    render: (_, row) => (
                      <Button
                        size="small"
                        type="link"
                        loading={testingNode === row.name}
                        onClick={() => handleTestNode(row.name)}
                      >
                        测速
                      </Button>
                    ),
                  },
                ]}
              />
            )}
          </Card>
        )
      })}
    </div>
  )
}

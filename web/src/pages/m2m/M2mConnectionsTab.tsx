import { useMemo } from "react"
import { App as AntdApp, Button, Card, Popconfirm, Space, Statistic, Table, Tag, Typography } from "antd"
import { CloseOutlined } from "@ant-design/icons"
import { debugApi } from "@/core/api/endpoints"
import type { M2mConnectionItem, M2mConnectionsData } from "@/core/api/m2mRuntimeTypes"
import { formatBytes } from "./format"

interface M2mConnectionsTabProps {
  data: M2mConnectionsData | null
  loading: boolean
  onRefresh: () => void
}

/** 活跃连接与分节点流量汇总 Tab。 */
export function M2mConnectionsTab({ data, loading, onRefresh }: M2mConnectionsTabProps) {
  const { message } = AntdApp.useApp()
  const connections = useMemo(() => data?.connections ?? [], [data?.connections])

  const nodeSummary = useMemo(() => {
    const map = new Map<string, { node: string; count: number; down: number; up: number }>()
    for (const c of connections) {
      const node = c.chains[0] || "DIRECT"
      const cur = map.get(node) ?? { node, count: 0, down: 0, up: 0 }
      cur.count += 1
      cur.down += c.download
      cur.up += c.upload
      map.set(node, cur)
    }
    return Array.from(map.values()).sort((a, b) => b.down + b.up - (a.down + a.up))
  }, [connections])

  const handleCloseOne = async (id: string) => {
    try {
      await debugApi.closeM2mConnections({ id })
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "关闭连接失败")
    }
  }

  const handleCloseAll = async () => {
    try {
      await debugApi.closeM2mConnections({ all: true })
      message.success("已关闭全部连接")
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "关闭全部连接失败")
    }
  }

  return (
    <div className="flex flex-col gap-3">
      <Card size="small">
        <Space size={24} wrap className="w-full justify-between">
          <Space size={24} wrap>
            <Statistic title="活跃连接" value={connections.length} />
            <Statistic title="累计下载" value={formatBytes(data?.downloadTotal ?? 0)} />
            <Statistic title="累计上传" value={formatBytes(data?.uploadTotal ?? 0)} />
          </Space>
          <Popconfirm
            title="确认关闭所有活跃连接？"
            onConfirm={handleCloseAll}
            disabled={connections.length === 0}
          >
            <Button danger size="small" disabled={connections.length === 0}>
              关闭全部连接
            </Button>
          </Popconfirm>
        </Space>
      </Card>

      {nodeSummary.length > 0 && (
        <Card size="small" title="分节点汇总">
          <Space wrap size={[8, 8]}>
            {nodeSummary.map((item) => (
              <Tag key={item.node} className="mono !m-0">
                {item.node} ({item.count}) · ↓{formatBytes(item.down)} ↑{formatBytes(item.up)}
              </Tag>
            ))}
          </Space>
        </Card>
      )}

      <Card size="small" title="活跃连接明细">
        <Table<M2mConnectionItem>
          size="small"
          rowKey="id"
          loading={loading}
          dataSource={connections}
          scroll={{ x: 760 }}
          pagination={{ pageSize: 20, showSizeChanger: false }}
          columns={[
            {
              title: "目标",
              key: "target",
              render: (_, c) => {
                const host = c.host || c.destinationIp || "-"
                return (
                  <span className="mono text-xs break-all">
                    {c.destinationPort ? `${host}:${c.destinationPort}` : host}
                  </span>
                )
              },
            },
            {
              title: "协议",
              dataIndex: "network",
              key: "network",
              width: 72,
              render: (v: string) => <Tag className="!m-0">{v.toUpperCase()}</Tag>,
            },
            {
              title: "链路",
              key: "chains",
              render: (_, c) => (
                <Typography.Text type="secondary" className="text-xs">
                  {[...c.chains].reverse().join(" → ") || "-"}
                </Typography.Text>
              ),
            },
            {
              title: "规则",
              dataIndex: "rule",
              key: "rule",
              width: 120,
              render: (v: string) => <span className="text-xs">{v || "-"}</span>,
            },
            {
              title: "流量",
              key: "traffic",
              width: 150,
              render: (_, c) => (
                <span className="mono text-xs">
                  ↓{formatBytes(c.download)} ↑{formatBytes(c.upload)}
                </span>
              ),
            },
            {
              title: "操作",
              key: "action",
              width: 64,
              align: "center",
              render: (_, c) => (
                <Popconfirm
                  title="确认断开此连接？"
                  okText="断开"
                  cancelText="取消"
                  onConfirm={() => handleCloseOne(c.id)}
                >
                  <Button size="small" type="text" danger icon={<CloseOutlined />} />
                </Popconfirm>
              ),
            },
          ]}
        />
      </Card>
    </div>
  )
}

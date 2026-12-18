import { useMemo } from "react"
import { Alert, Button, Card, Col, Row, Space, Statistic, Table, Tag, Tooltip, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { ReloadOutlined } from "@ant-design/icons"
import { useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { PluginSlotItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { PluginLogsCard } from "./plugins/PluginLogsCard"

function formatBytes(bytes: number): string {
  if (!bytes) return "-"
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

export default function PluginsPage() {
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const pluginsQuery = useQuery({
    queryKey: ["plugins"],
    queryFn: ({ signal }) => debugApi.getPlugins({ signal }),
    enabled: Boolean(token) && !authRequired,
    retry: false,
    refetchInterval: !authRequired ? 3_000 : false,
  })

  const allSlots = useMemo<PluginSlotItem[]>(() => {
    const data = pluginsQuery.data
    if (!data) return []
    return [...data.input, ...data.output]
  }, [pluginsQuery.data])

  const columns: ColumnsType<PluginSlotItem> = [
    {
      title: "类型 / 槽位",
      key: "slot",
      width: 140,
      render: (_, r) => (
        <Space size={4}>
          <Tag color={r.kind === "input" ? "cyan" : "purple"}>{r.kind.toUpperCase()}</Tag>
          <Typography.Text strong>Slot {r.slot}</Typography.Text>
        </Space>
      ),
    },
    {
      title: "状态",
      key: "status",
      width: 120,
      render: (_, r) => (
        <Space direction="vertical" size={2}>
          <Tag color={r.loaded ? "success" : r.installed ? "warning" : "default"}>
            {r.loaded ? "已加载" : r.installed ? "未加载" : "未安装"}
          </Tag>
          {r.capabilities.length > 0 && (
            <Space size={2}>
              {r.capabilities.map((c) => (
                <Tag key={c} className="!text-[10px] !leading-4">
                  {c}
                </Tag>
              ))}
            </Space>
          )}
        </Space>
      ),
    },
    {
      title: "绑定组件",
      dataIndex: "boundComponents",
      key: "boundComponents",
      width: 160,
      render: (list: string[]) =>
        list.length === 0 ? (
          <Typography.Text type="secondary">-</Typography.Text>
        ) : (
          <Space wrap size={4}>
            {list.map((name) => (
              <Tag key={name}>{name}</Tag>
            ))}
          </Space>
        ),
    },
    {
      title: "调用统计 (总/改/丢/过/错)",
      key: "stats",
      width: 210,
      render: (_, r) => (
        <Space size={4} wrap>
          <Tag>{r.stats.callCount}</Tag>
          <Tag color="blue">改 {r.stats.modifyCount}</Tag>
          <Tag color="gold">丢 {r.stats.dropCount}</Tag>
          <Tag color="default">过 {r.stats.passCount}</Tag>
          {r.stats.errorCount > 0 && <Tag color="error">错 {r.stats.errorCount}</Tag>}
        </Space>
      ),
    },
    {
      title: "平均耗时",
      key: "avgTimeMs",
      width: 95,
      render: (_, r) => `${r.stats.avgTimeMs.toFixed(2)} ms`,
    },
    {
      title: "大小",
      dataIndex: "installedSizeBytes",
      key: "size",
      width: 90,
      render: (v: number) => formatBytes(v),
    },
    {
      title: "来源 / 错误",
      key: "source",
      render: (_, r) => (
        <div className="space-y-0.5 text-xs">
          {r.configuredUrl && (
            <Tooltip title={r.configuredUrl}>
              <div className="max-w-xs truncate opacity-80">{r.configuredUrl}</div>
            </Tooltip>
          )}
          <Tooltip title={r.installedPath}>
            <div className="max-w-xs truncate opacity-50">{r.installedPath}</div>
          </Tooltip>
          {r.error && <Typography.Text type="danger">{r.error}</Typography.Text>}
        </div>
      ),
    },
  ]

  const summary = pluginsQuery.data?.summary

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          插件状态与日志
          {pluginsQuery.data?.abi && (
            <Tag color="geekblue" className="ml-2 align-middle">
              ABI: {pluginsQuery.data.abi}
            </Tag>
          )}
        </Typography.Title>
        <Button
          size="small"
          icon={<ReloadOutlined />}
          loading={pluginsQuery.isFetching}
          onClick={() => void pluginsQuery.refetch()}
        >
          刷新状态
        </Button>
      </div>

      <Row gutter={[12, 12]}>
        <Col xs={12} sm={8} md={4}>
          <Card size="small">
            <Statistic
              title="已加载 / 总槽位"
              value={summary?.loadedSlots ?? 0}
              suffix={`/ ${summary?.totalSlots ?? 0}`}
            />
          </Card>
        </Col>
        <Col xs={12} sm={8} md={4}>
          <Card size="small">
            <Statistic title="总调用" value={summary?.totalCalls ?? 0} />
          </Card>
        </Col>
        <Col xs={12} sm={8} md={4}>
          <Card size="small">
            <Statistic title="修改 (Modify)" value={summary?.totalModify ?? 0} />
          </Card>
        </Col>
        <Col xs={12} sm={8} md={4}>
          <Card size="small">
            <Statistic title="丢弃 (Drop)" value={summary?.totalDrop ?? 0} />
          </Card>
        </Col>
        <Col xs={12} sm={8} md={4}>
          <Card size="small">
            <Statistic title="透传 (Pass)" value={summary?.totalPass ?? 0} />
          </Card>
        </Col>
        <Col xs={12} sm={8} md={4}>
          <Card size="small">
            <Statistic
              title="错误 (Error)"
              value={summary?.totalErrors ?? 0}
              valueStyle={(summary?.totalErrors ?? 0) > 0 ? { color: "#cf1322" } : undefined}
            />
          </Card>
        </Col>
      </Row>

      {pluginsQuery.isError && (
        <Alert
          type="error"
          showIcon
          message="加载插件状态失败"
          description={
            pluginsQuery.error instanceof Error
              ? pluginsQuery.error.message
              : "无法连接到手机调试 API"
          }
          action={
            <Button
              size="small"
              loading={pluginsQuery.isFetching}
              onClick={() => void pluginsQuery.refetch()}
            >
              立即重试
            </Button>
          }
        />
      )}

      <Card size="small" title="插件槽位列表">
        <Table
          size="small"
          rowKey={(r) => `${r.kind}-${r.slot}`}
          loading={pluginsQuery.isPending || (pluginsQuery.isFetching && allSlots.length === 0)}
          dataSource={allSlots}
          columns={columns}
          pagination={false}
          scroll={{ x: 900 }}
          locale={{ emptyText: "当前配置未启用或安装任何原生插件" }}
        />
      </Card>

      <PluginLogsCard slots={allSlots} />
    </div>
  )
}

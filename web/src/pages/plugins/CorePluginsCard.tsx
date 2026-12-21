import { useNavigate } from "react-router"
import { Button, Card, Space, Table, Tag, Tooltip, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { ExportOutlined } from "@ant-design/icons"
import type { CorePluginItem } from "@/core/api/traceNotificationTypes"

function formatBytes(bytes: number): string {
  if (!bytes) return "-"
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

function formatUpdatedTime(ms?: number): string {
  if (!ms) return ""
  return new Date(ms).toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hour12: false,
  })
}

function statusTag(item: CorePluginItem) {
  if (item.running) return <Tag color="success">运行中</Tag>
  if (item.loaded) return <Tag color="processing">已加载</Tag>
  if (item.runtimeStatus === "error") return <Tag color="error">异常</Tag>
  if (item.installed) return <Tag color="warning">已安装（未运行）</Tag>
  return <Tag color="default">未安装</Tag>
}

interface CorePluginsCardProps {
  items: CorePluginItem[]
  loading?: boolean
}

/** 核心原生插件（如 m2m / udp2raw）展示卡片。 */
export function CorePluginsCard({ items, loading }: CorePluginsCardProps) {
  const navigate = useNavigate()

  const columns: ColumnsType<CorePluginItem> = [
    {
      title: "核心插件",
      key: "name",
      width: 170,
      render: (_, r) => (
        <Space direction="vertical" size={2}>
          <Space size={4}>
            <Tag color={r.name === "m2m" ? "geekblue" : "volcano"}>{r.name.toUpperCase()}</Tag>
            <Typography.Text strong>{r.pluginName}</Typography.Text>
          </Space>
          {r.version && (
            <Typography.Text type="secondary" className="text-xs">
              版本：{r.version}
            </Typography.Text>
          )}
        </Space>
      ),
    },
    {
      title: "运行状态",
      key: "status",
      width: 190,
      render: (_, r) => (
        <Space direction="vertical" size={2}>
          <Space size={4} wrap>
            {statusTag(r)}
            {r.runtimeStatus && <Tag className="!m-0 !text-[11px]">{r.runtimeStatus}</Tag>}
          </Space>
          {r.activeCandidate && (
            <Typography.Text className="text-xs">当前候选：{r.activeCandidate}</Typography.Text>
          )}
          {r.statusMessage && (
            <Typography.Text type="secondary" className="text-xs">
              {r.statusMessage}
            </Typography.Text>
          )}
        </Space>
      ),
    },
    {
      title: "关联配置",
      key: "bound",
      width: 210,
      render: (_, r) =>
        r.boundComponents.length === 0 ? (
          <Typography.Text type="secondary">-</Typography.Text>
        ) : (
          <Space wrap size={4}>
            {r.boundComponents.slice(0, 4).map((name) => (
              <Tag key={name} className="!m-0">
                {name}
              </Tag>
            ))}
            {r.boundComponents.length > 4 && (
              <Tooltip title={r.boundComponents.join(", ")}>
                <Tag className="!m-0">+{r.boundComponents.length - 4}</Tag>
              </Tooltip>
            )}
          </Space>
        ),
    },
    {
      title: "大小 / 更新时间",
      key: "size",
      width: 150,
      render: (_, r) => (
        <div className="text-xs">
          <div>{formatBytes(r.installedSizeBytes)}</div>
          {r.installedModifiedMs > 0 && (
            <div className="opacity-60">{formatUpdatedTime(r.installedModifiedMs)}</div>
          )}
        </div>
      ),
    },
    {
      title: "来源 / 路径 / 操作",
      key: "source",
      render: (_, r) => (
        <div className="flex flex-col gap-1 text-xs">
          {r.configuredUrl && (
            <Tooltip title={r.configuredUrl}>
              <div className="max-w-lg truncate opacity-85">url: {r.configuredUrl}</div>
            </Tooltip>
          )}
          <Tooltip title={r.installedPath}>
            <div className="max-w-lg truncate opacity-50">{r.installedPath}</div>
          </Tooltip>
          {r.error && <Typography.Text type="danger">{r.error}</Typography.Text>}
          {r.name === "m2m" && (
            <div>
              <Button
                size="small"
                type="link"
                icon={<ExportOutlined />}
                className="!h-auto !p-0 !text-xs"
                onClick={() => navigate("/m2m")}
              >
                前往 M2M 管理页
              </Button>
            </div>
          )}
        </div>
      ),
    },
  ]

  return (
    <Card size="small" title={`核心插件 (${items.length})`}>
      <Table
        size="small"
        rowKey="name"
        loading={loading}
        dataSource={items}
        columns={columns}
        pagination={false}
        scroll={{ x: 860 }}
        locale={{ emptyText: "未安装或配置核心插件（m2m / udp2raw）" }}
      />
    </Card>
  )
}

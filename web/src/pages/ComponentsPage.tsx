import { useMemo, useState } from "react"
import {
  Button,
  Card,
  Descriptions,
  Drawer,
  Input,
  Select,
  Space,
  Switch,
  Table,
  Tag,
  Typography,
} from "antd"
import { ReloadOutlined, SearchOutlined } from "@ant-design/icons"
import { useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { ComponentItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"

export default function ComponentsPage() {
  const token = useAppStore((s) => s.token)
  const [selectedType, setSelectedType] = useState<string | undefined>(undefined)
  const [onlyError, setOnlyError] = useState(false)
  const [runningFilter, setRunningFilter] = useState<string>("all")
  const [keyword, setKeyword] = useState("")
  const [activeItem, setActiveItem] = useState<ComponentItem | null>(null)

  const compQ = useQuery({
    queryKey: ["components", "all"],
    queryFn: () => debugApi.getComponents(),
    enabled: Boolean(token),
    refetchInterval: 5_000,
  })

  const typeEntries = useMemo(() => Object.entries(compQ.data?.byType ?? {}), [compQ.data])

  const filteredItems = useMemo(() => {
    const items = compQ.data?.items ?? []
    const kw = keyword.trim().toLowerCase()
    return items.filter((item) => {
      if (selectedType && item.type !== selectedType) return false
      if (onlyError && !item.error) return false
      if (runningFilter === "running" && !item.running) return false
      if (runningFilter === "stopped" && item.running) return false
      if (runningFilter === "disabled" && item.enabled) return false
      if (kw) {
        const hay =
          `${item.id} ${item.name} ${item.type} ${item.details ?? ""} ${item.error ?? ""} ${item.notEnabledReason ?? ""}`.toLowerCase()
        if (!hay.includes(kw)) return false
      }
      return true
    })
  }, [compQ.data, selectedType, onlyError, runningFilter, keyword])

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          组件状态 ({filteredItems.length} / {compQ.data?.total ?? 0})
        </Typography.Title>
        <Button icon={<ReloadOutlined />} loading={compQ.isFetching} onClick={() => compQ.refetch()}>
          刷新
        </Button>
      </div>

      <Card size="small">
        <Space wrap size={[8, 8]}>
          <Tag.CheckableTag checked={!selectedType} onChange={() => setSelectedType(undefined)}>
            全部 ({compQ.data?.total ?? 0})
          </Tag.CheckableTag>
          {typeEntries.map(([type, stat]) => (
            <Tag.CheckableTag
              key={type}
              checked={selectedType === type}
              onChange={(checked) => setSelectedType(checked ? type : undefined)}
            >
              {type} {stat.running}/{stat.total}
              {stat.errors > 0 ? ` · 错${stat.errors}` : ""}
            </Tag.CheckableTag>
          ))}
        </Space>
      </Card>

      <Card size="small">
        <Space wrap className="mb-3">
          <Input
            allowClear
            prefix={<SearchOutlined />}
            placeholder="搜索 ID / 名称 / 详情 / 错误"
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            style={{ width: 260 }}
          />
          <Select
            value={runningFilter}
            onChange={setRunningFilter}
            style={{ width: 140 }}
            options={[
              { label: "全部状态", value: "all" },
              { label: "运行中", value: "running" },
              { label: "未运行", value: "stopped" },
              { label: "未启用", value: "disabled" },
            ]}
          />
          <Space size={6}>
            <Switch size="small" checked={onlyError} onChange={setOnlyError} />
            <Typography.Text className="text-xs">仅看异常</Typography.Text>
          </Space>
        </Space>

        <Table<ComponentItem>
          size="small"
          rowKey="id"
          loading={compQ.isLoading}
          dataSource={filteredItems}
          pagination={{ pageSize: 20, showSizeChanger: true }}
          onRow={(record) => ({
            onClick: () => setActiveItem(record),
            className: "cursor-pointer",
          })}
          columns={[
            {
              title: "类型",
              dataIndex: "type",
              width: 140,
              render: (v: string) => <Tag color="geekblue">{v}</Tag>,
            },
            {
              title: "名称",
              dataIndex: "name",
              width: 180,
              render: (v: string, r) => (
                <div>
                  <div className="font-medium">{v}</div>
                  {r.id !== v && (
                    <Typography.Text type="secondary" className="mono text-xs">
                      {r.id}
                    </Typography.Text>
                  )}
                </div>
              ),
            },
            {
              title: "状态",
              width: 140,
              render: (_, r) => (
                <Space size={4}>
                  <Tag color={r.enabled ? "blue" : "default"}>{r.enabled ? "启用" : "禁用"}</Tag>
                  <Tag color={r.running ? "success" : r.error ? "error" : "warning"}>
                    {r.running ? "运行中" : "已停止"}
                  </Tag>
                </Space>
              ),
            },
            {
              title: "错误 / 详情",
              render: (_, r) => (
                <div className="max-w-xl truncate text-xs">
                  {r.error ? (
                    <Typography.Text type="danger">{r.error}</Typography.Text>
                  ) : r.notEnabledReason ? (
                    <Typography.Text type="warning">{r.notEnabledReason}</Typography.Text>
                  ) : (
                    <Typography.Text type="secondary">{r.details || "-"}</Typography.Text>
                  )}
                </div>
              ),
            },
          ]}
        />
      </Card>

      <Drawer
        title={activeItem ? `${activeItem.name} (${activeItem.type})` : "组件详情"}
        open={Boolean(activeItem)}
        onClose={() => setActiveItem(null)}
        width={520}
      >
        {activeItem && (
          <Descriptions column={1} size="small" bordered>
            <Descriptions.Item label="ID">
              <span className="mono">{activeItem.id}</span>
            </Descriptions.Item>
            <Descriptions.Item label="类型">{activeItem.type}</Descriptions.Item>
            <Descriptions.Item label="状态">
              <Space>
                <Tag color={activeItem.enabled ? "blue" : "default"}>
                  {activeItem.enabled ? "启用" : "禁用"}
                </Tag>
                <Tag color={activeItem.running ? "success" : "warning"}>
                  {activeItem.running ? "运行中" : "未运行"}
                </Tag>
              </Space>
            </Descriptions.Item>
            {activeItem.notEnabledReason && (
              <Descriptions.Item label="未启用原因">
                {activeItem.notEnabledReason}
              </Descriptions.Item>
            )}
            {activeItem.error && (
              <Descriptions.Item label="错误信息">
                <Typography.Text type="danger" className="mono whitespace-pre-wrap text-xs">
                  {activeItem.error}
                </Typography.Text>
              </Descriptions.Item>
            )}
            {activeItem.details && (
              <Descriptions.Item label="运行详情">
                <pre className="mono m-0 whitespace-pre-wrap text-xs">{activeItem.details}</pre>
              </Descriptions.Item>
            )}
            {activeItem.upstreamLinks && activeItem.upstreamLinks.length > 0 && (
              <Descriptions.Item label="上游链接">
                <Space direction="vertical" size={4}>
                  {activeItem.upstreamLinks.map((u) => (
                    <div key={u.linkId} className="text-xs">
                      <Tag color={u.connected ? "success" : "error"}>
                        {u.connected ? "已连" : "断开"}
                      </Tag>
                      <span className="mono">{u.linkId}</span> ({u.type})
                    </div>
                  ))}
                </Space>
              </Descriptions.Item>
            )}
            {activeItem.copyableLinks && activeItem.copyableLinks.length > 0 && (
              <Descriptions.Item label="访问地址">
                <Space direction="vertical" size={4}>
                  {activeItem.copyableLinks.map((link) => (
                    <Typography.Text key={link} copyable className="mono text-xs">
                      {link}
                    </Typography.Text>
                  ))}
                </Space>
              </Descriptions.Item>
            )}
          </Descriptions>
        )}
      </Drawer>
    </div>
  )
}

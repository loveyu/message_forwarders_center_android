import { Button, Card, Space, Table, Tag, Typography } from "antd"
import type { ComponentItem } from "@/core/api/types"

interface ProblemComponentsCardProps {
  items: ComponentItem[]
  onViewAll: () => void
}

/** 概览页「异常或未就绪组件」列表卡片。 */
export function ProblemComponentsCard({ items, onViewAll }: ProblemComponentsCardProps) {
  return (
    <Card
      size="small"
      title={`异常或未就绪组件 (${items.length})`}
      extra={
        <Button type="link" size="small" onClick={onViewAll}>
          查看全部组件
        </Button>
      }
    >
      <Table<ComponentItem>
        size="small"
        rowKey={(r) => `${r.type}:${r.id}`}
        pagination={false}
        scroll={{ x: 640 }}
        dataSource={items}
        locale={{ emptyText: "当前无异常组件" }}
        columns={[
          { title: "类型", dataIndex: "type", width: 130, render: (v: string) => <Tag>{v}</Tag> },
          { title: "名称 / ID", dataIndex: "name", width: 200 },
          {
            title: "状态",
            width: 120,
            render: (_, r) => (
              <Space size={4}>
                <Tag color={r.enabled ? "blue" : "default"}>{r.enabled ? "启用" : "禁用"}</Tag>
                <Tag color={r.running ? "success" : "warning"}>
                  {r.running ? "运行" : "未运行"}
                </Tag>
              </Space>
            ),
          },
          {
            title: "错误 / 详情",
            render: (_, r) => (
              <Typography.Text type={r.error ? "danger" : "secondary"} className="text-xs">
                {r.error || r.notEnabledReason || r.details || "-"}
              </Typography.Text>
            ),
          },
        ]}
      />
    </Card>
  )
}

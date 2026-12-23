import { Button, Empty, Popconfirm, Space, Table, Tag, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { DeleteOutlined, EditOutlined } from "@ant-design/icons"
import type {
  AppCheckTarget,
  AppCheckTargetResult,
  OngoingAppItem,
} from "@/core/api/toolsTypes"

function statusTag(row: AppCheckTargetResult) {
  if (!row.target.enabled) return <Tag className="!m-0">已禁用</Tag>
  if (row.invalidTarget) return <Tag color="magenta" className="!m-0">已失效</Tag>
  if (row.status === "healthy") return <Tag color="green" className="!m-0">正常</Tag>
  if (row.status === "warning") return <Tag color="orange" className="!m-0">告警</Tag>
  return <Tag color="red" className="!m-0">异常/未运行</Tag>
}

interface AppCheckResultListProps {
  results: AppCheckTargetResult[]
  isMobile: boolean
  onToggleEnabled: (target: AppCheckTarget) => void
  onEdit: (target: AppCheckTarget) => void
  onDelete: (id: string) => void
}

export function AppCheckResultList({
  results,
  isMobile,
  onToggleEnabled,
  onEdit,
  onDelete,
}: AppCheckResultListProps) {
  if (results.length === 0) return null

  if (isMobile) {
    return (
      <div className="flex flex-col gap-2">
        {results.map((row) => (
          <div
            key={row.target.id}
            className="rounded-lg border border-black/10 p-2.5 dark:border-white/10"
          >
            <div className="flex items-start justify-between gap-2">
              <div className="min-w-0 flex-1">
                <Typography.Text strong className="block truncate">
                  {row.target.name}
                </Typography.Text>
                {row.target.packageName && (
                  <div className="mono truncate text-xs text-black/55 dark:text-white/55">
                    {row.target.packageName}
                  </div>
                )}
              </div>
              {statusTag(row)}
            </div>
            <div className="mt-1.5 flex flex-col gap-1 text-xs">
              <div>{row.summary}</div>
              {row.probeWarning && (
                <div className="text-amber-600 dark:text-amber-400">探针提示: {row.probeWarning}</div>
              )}
              {row.resolvedFilePath && (
                <div className="mono break-all text-black/60 dark:text-white/60">
                  文件: {row.resolvedFilePath} (
                  {row.fileExists == null ? "权限不足" : row.fileExists ? `${row.fileAgeSeconds ?? 0}s 前` : "不存在"})
                </div>
              )}
              {row.target.tcpPort > 0 && (
                <div className="mono text-black/60 dark:text-white/60">
                  TCP {row.target.tcpHost || "127.0.0.1"}:{row.target.tcpPort} →{" "}
                  {row.tcpReachable ? `可达 ${row.tcpLatencyMs}ms` : "不可达"}
                </div>
              )}
            </div>
            <div className="mt-2 flex justify-end gap-1">
              <Button size="small" onClick={() => onToggleEnabled(row.target)}>
                {row.target.enabled ? "禁用" : "启用"}
              </Button>
              <Button size="small" icon={<EditOutlined />} onClick={() => onEdit(row.target)}>
                编辑
              </Button>
              <Popconfirm title="确认删除？" onConfirm={() => onDelete(row.target.id)}>
                <Button size="small" danger icon={<DeleteOutlined />}>
                  删除
                </Button>
              </Popconfirm>
            </div>
          </div>
        ))}
      </div>
    )
  }

  const columns: ColumnsType<AppCheckTargetResult> = [
    {
      title: "检查项",
      width: 190,
      render: (_, row) => (
        <div>
          <Typography.Text strong>{row.target.name}</Typography.Text>
          {row.target.packageName && (
            <div className="mono text-xs text-black/55 dark:text-white/55">
              {row.target.packageName}
              {row.versionName ? ` (v${row.versionName})` : ""}
            </div>
          )}
        </div>
      ),
    },
    { title: "状态", width: 105, render: (_, row) => statusTag(row) },
    {
      title: "综合结论与探针详情",
      render: (_, row) => (
        <div className="flex flex-col gap-1 text-xs">
          <div>{row.summary}</div>
          {row.probeWarning && (
            <div className="text-amber-600 dark:text-amber-400">探针提示: {row.probeWarning}</div>
          )}
          {row.resolvedFilePath && (
            <div className="mono break-all text-black/60 dark:text-white/60">
              文件: {row.resolvedFilePath} (
              {row.fileExists == null ? "权限不足" : row.fileExists ? `${row.fileAgeSeconds ?? 0}s 前更新` : "不存在"})
            </div>
          )}
          {row.target.tcpPort > 0 && (
            <div className="mono text-black/60 dark:text-white/60">
              TCP {row.target.tcpHost || "127.0.0.1"}:{row.target.tcpPort} →{" "}
              {row.tcpReachable ? `可达 ${row.tcpLatencyMs}ms` : `不可达 (${row.tcpError ?? "失败"})`}
            </div>
          )}
          {row.notificationTitles.length > 0 && (
            <div className="break-all text-black/60 dark:text-white/60">
              通知: {row.notificationTitles.join(" | ")}
            </div>
          )}
        </div>
      ),
    },
    {
      title: "操作",
      width: 148,
      render: (_, row) => (
        <Space size={4}>
          <Button type="link" size="small" className="!px-1" onClick={() => onToggleEnabled(row.target)}>
            {row.target.enabled ? "禁用" : "启用"}
          </Button>
          <Button
            type="text"
            size="small"
            icon={<EditOutlined />}
            onClick={() => onEdit(row.target)}
          />
          <Popconfirm title="确认删除该检查项？" onConfirm={() => onDelete(row.target.id)}>
            <Button type="text" danger size="small" icon={<DeleteOutlined />} />
          </Popconfirm>
        </Space>
      ),
    },
  ]

  return (
    <Table<AppCheckTargetResult>
      size="small"
      rowKey={(r) => r.target.id}
      columns={columns}
      dataSource={results}
      pagination={false}
      scroll={{ x: 760 }}
    />
  )
}

interface OngoingAppListProps {
  apps: OngoingAppItem[]
  existingPkgs: Set<string>
  isMobile: boolean
  onQuickAdd: (app: OngoingAppItem) => void
}

export function OngoingAppList({
  apps,
  existingPkgs,
  isMobile,
  onQuickAdd,
}: OngoingAppListProps) {
  if (apps.length === 0) {
    return <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无符合条件的常驻应用" />
  }

  if (isMobile) {
    return (
      <div className="flex flex-col gap-2">
        {apps.map((app) => (
          <div
            key={app.packageName}
            className="rounded-lg border border-black/10 p-2.5 dark:border-white/10"
          >
            <div className="flex items-start justify-between gap-2">
              <div className="min-w-0 flex-1">
                <Space size={4} wrap>
                  <Typography.Text strong>{app.appName}</Typography.Text>
                  <Tag color="blue" className="!m-0">
                    ×{app.ongoingCount}
                  </Tag>
                  {app.systemApp && <Tag className="!m-0">系统</Tag>}
                </Space>
                <div className="mono mt-0.5 break-all text-xs text-black/55 dark:text-white/55">
                  {app.packageName}
                </div>
              </div>
              <Button
                size="small"
                disabled={existingPkgs.has(app.packageName)}
                onClick={() => onQuickAdd(app)}
              >
                {existingPkgs.has(app.packageName) ? "已添加" : "加入检查"}
              </Button>
            </div>
            {app.titles.length > 0 && (
              <div className="mt-1.5 break-all text-xs text-black/65 dark:text-white/65">
                {app.titles.join(" | ")}
              </div>
            )}
          </div>
        ))}
      </div>
    )
  }

  const columns: ColumnsType<OngoingAppItem> = [
    {
      title: "应用",
      width: 220,
      render: (_, row) => (
        <div>
          <Space size={4} wrap>
            <Typography.Text strong>{row.appName}</Typography.Text>
            {row.systemApp && <Tag className="!m-0">系统</Tag>}
          </Space>
          <div className="mono text-xs text-black/55 dark:text-white/55">{row.packageName}</div>
        </div>
      ),
    },
    {
      title: "常驻",
      dataIndex: "ongoingCount",
      width: 72,
      render: (c: number) => (
        <Tag color="blue" className="!m-0">
          {c}
        </Tag>
      ),
    },
    {
      title: "通知摘要",
      dataIndex: "titles",
      render: (titles: string[]) => (
        <Typography.Text type="secondary" className="text-xs break-all">
          {titles.join(" | ") || "-"}
        </Typography.Text>
      ),
    },
    {
      title: "操作",
      width: 96,
      render: (_, row) => (
        <Button
          size="small"
          disabled={existingPkgs.has(row.packageName)}
          onClick={() => onQuickAdd(row)}
        >
          {existingPkgs.has(row.packageName) ? "已添加" : "加入检查"}
        </Button>
      ),
    },
  ]

  return (
    <Table<OngoingAppItem>
      size="small"
      rowKey="packageName"
      columns={columns}
      dataSource={apps}
      pagination={false}
      scroll={{ x: 680 }}
    />
  )
}

import { useNavigate } from "react-router"
import { Button, Card, Empty, Spin, Table, Tag, Tooltip, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { ExportOutlined } from "@ant-design/icons"
import type { CorePluginItem } from "@/core/api/traceNotificationTypes"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { formatPluginBytes, formatPluginTime } from "./format"

function statusTag(item: CorePluginItem) {
  if (item.running) return <Tag color="success" className="!m-0">运行中</Tag>
  if (item.loaded) return <Tag color="processing" className="!m-0">已加载</Tag>
  if (item.runtimeStatus === "error") return <Tag color="error" className="!m-0">异常</Tag>
  if (item.installed) return <Tag color="warning" className="!m-0">已安装（未运行）</Tag>
  return <Tag color="default" className="!m-0">未安装</Tag>
}

/** 仅在 runtimeStatus 携带中文主标签未覆盖的细分状态时额外补充展示，避免「运行中 + running」重复。 */
function extraRuntimeStatus(item: CorePluginItem): string | null {
  const status = item.runtimeStatus?.trim()
  if (!status) return null
  if (item.running && status === "running") return null
  if (status === "error" || status === "installed" || status === "missing") return null
  return status
}

/** 若 statusMessage 仅精确匹配后端默认运行态模板（"m2m 运行中: <candidate>"），则不重复展示。 */
function distinctStatusMessage(item: CorePluginItem): string | null {
  const msg = item.statusMessage?.trim()
  if (!msg) return null
  if (item.error && msg === item.error.trim()) return null
  if (item.running && item.activeCandidate && msg === `m2m 运行中: ${item.activeCandidate}`) {
    return null
  }
  return msg
}

function renderBoundTags(boundComponents: string[]) {
  if (boundComponents.length === 0) {
    return <Typography.Text type="secondary">-</Typography.Text>
  }
  return (
    <div className="flex flex-wrap gap-1">
      {boundComponents.slice(0, 4).map((name) => (
        <Tag key={name} className="!m-0 max-w-full truncate">
          {name}
        </Tag>
      ))}
      {boundComponents.length > 4 && (
        <Tooltip title={boundComponents.join(", ")}>
          <Tag className="!m-0">+{boundComponents.length - 4}</Tag>
        </Tooltip>
      )}
    </div>
  )
}

interface CorePluginsCardProps {
  items: CorePluginItem[]
  loading?: boolean
}

/** 核心原生插件（如 m2m / udp2raw）展示卡片。 */
export function CorePluginsCard({ items, loading }: CorePluginsCardProps) {
  const navigate = useNavigate()
  const isMobile = useIsMobile()

  const columns: ColumnsType<CorePluginItem> = [
    {
      title: "核心插件",
      key: "name",
      width: 240,
      render: (_, r) => (
        <div className="flex min-w-0 flex-col gap-1">
          <div className="flex flex-wrap items-center gap-1.5">
            <Tag
              color={
                r.name === "m2m"
                  ? "geekblue"
                  : r.name === "cli"
                    ? "cyan"
                    : r.name === "syncthing"
                      ? "purple"
                      : "volcano"
              }
              className="!m-0 shrink-0"
            >
              {r.name.toUpperCase()}
            </Tag>
            <Typography.Text strong className="whitespace-nowrap">
              {r.pluginName}
            </Typography.Text>
          </div>
          {r.version && (
            <Tooltip title={r.version}>
              <Typography.Text type="secondary" className="mono truncate text-xs">
                {r.version}
              </Typography.Text>
            </Tooltip>
          )}
        </div>
      ),
    },
    {
      title: "运行状态",
      key: "status",
      width: 190,
      render: (_, r) => {
        const extraStatus = extraRuntimeStatus(r)
        const extraMsg = distinctStatusMessage(r)
        return (
          <div className="flex min-w-0 flex-col gap-1">
            <div className="flex flex-wrap items-center gap-1.5">
              {statusTag(r)}
              {extraStatus && <Tag className="!m-0 !text-[11px]">{extraStatus}</Tag>}
            </div>
            {r.activeCandidate && (
              <Tooltip title={r.activeCandidate}>
                <Typography.Text className="truncate text-xs">
                  {r.name === "syncthing" ? "Device ID" : "当前候选"}：{r.activeCandidate}
                </Typography.Text>
              </Tooltip>
            )}
            {extraMsg && (
              <Typography.Text type="secondary" className="break-words text-xs">
                {extraMsg}
              </Typography.Text>
            )}
          </div>
        )
      },
    },
    {
      title: "关联配置",
      key: "bound",
      width: 220,
      render: (_, r) => renderBoundTags(r.boundComponents),
    },
    {
      title: "大小 / 更新",
      key: "size",
      width: 125,
      render: (_, r) => (
        <div className="flex flex-col gap-0.5 whitespace-nowrap text-xs">
          <div>{formatPluginBytes(r.installedSizeBytes)}</div>
          {r.installedModifiedMs > 0 && (
            <div className="opacity-60">{formatPluginTime(r.installedModifiedMs)}</div>
          )}
        </div>
      ),
    },
    {
      title: "来源 / 路径 / 操作",
      key: "source",
      render: (_, r) => (
        <div className="flex min-w-0 flex-col gap-1 text-xs">
          {r.configuredUrl && (
            <Tooltip title={r.configuredUrl}>
              <div className="truncate opacity-85">url: {r.configuredUrl}</div>
            </Tooltip>
          )}
          <Tooltip title={r.installedPath}>
            <div className="mono truncate opacity-55">{r.installedPath}</div>
          </Tooltip>
          {r.error && (
            <Typography.Text type="danger" className="break-words">
              {r.error}
            </Typography.Text>
          )}
          {(r.name === "m2m" || r.name === "syncthing") && (
            <div>
              <Button
                size="small"
                type="link"
                icon={<ExportOutlined />}
                className="!h-auto !p-0 !text-xs"
                onClick={() => navigate(r.name === "m2m" ? "/m2m-proxies" : "/syncthing")}
              >
                {r.name === "m2m" ? "前往 M2M 管理页" : "前往 Syncthing 管理页"}
              </Button>
            </div>
          )}
        </div>
      ),
    },
  ]

  return (
    <Card size="small" title={`核心插件 (${items.length})`}>
      {isMobile ? (
        loading && items.length === 0 ? (
          <div className="flex justify-center py-6">
            <Spin size="small" />
          </div>
        ) : items.length === 0 ? (
          <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description="未安装或配置核心插件（m2m / udp2raw / cli / syncthing）"
          />
        ) : (
          <div className="flex flex-col gap-2.5">
            {items.map((r) => {
              const extraStatus = extraRuntimeStatus(r)
              const extraMsg = distinctStatusMessage(r)
              return (
                <div
                  key={r.name}
                  className="flex flex-col gap-2 rounded-lg border border-black/10 p-3 text-xs dark:border-white/10"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex min-w-0 items-center gap-1.5">
                      <Tag
                        color={
                          r.name === "m2m"
                            ? "geekblue"
                            : r.name === "cli"
                              ? "cyan"
                              : r.name === "syncthing"
                                ? "purple"
                                : "volcano"
                        }
                        className="!m-0 shrink-0"
                      >
                        {r.name.toUpperCase()}
                      </Tag>
                      <Typography.Text strong className="truncate">
                        {r.pluginName}
                      </Typography.Text>
                    </div>
                    <div className="flex items-center gap-1">
                      {statusTag(r)}
                      {extraStatus && <Tag className="!m-0 !text-[11px]">{extraStatus}</Tag>}
                    </div>
                  </div>

                  {r.version && (
                    <Typography.Text type="secondary" className="mono break-all text-xs">
                      {r.version}
                    </Typography.Text>
                  )}

                  <div className="flex flex-wrap items-center gap-x-4 gap-y-1">
                    {r.activeCandidate && (
                      <span>
                        <span className="opacity-60">
                          {r.name === "syncthing" ? "Device ID：" : "当前候选："}
                        </span>
                        <Typography.Text strong className="text-xs">
                          {r.activeCandidate}
                        </Typography.Text>
                      </span>
                    )}
                    <span>
                      <span className="opacity-60">大小：</span>
                      {formatPluginBytes(r.installedSizeBytes)}
                    </span>
                    {r.installedModifiedMs > 0 && (
                      <span className="opacity-60">{formatPluginTime(r.installedModifiedMs)}</span>
                    )}
                  </div>

                  {extraMsg && (
                    <Typography.Text type="secondary" className="break-words text-xs">
                      {extraMsg}
                    </Typography.Text>
                  )}

                  {r.boundComponents.length > 0 && (
                    <div className="flex flex-col gap-1">
                      <span className="opacity-60">关联配置 ({r.boundComponents.length})</span>
                      {renderBoundTags(r.boundComponents)}
                    </div>
                  )}

                  <div className="flex flex-col gap-0.5 border-t border-black/5 pt-2 dark:border-white/10">
                    {r.configuredUrl && (
                      <div className="break-all opacity-80">url: {r.configuredUrl}</div>
                    )}
                    <div className="mono break-all opacity-55">{r.installedPath}</div>
                    {r.error && (
                      <Typography.Text type="danger" className="break-words">
                        {r.error}
                      </Typography.Text>
                    )}
                  </div>

                  {(r.name === "m2m" || r.name === "syncthing") && (
                    <div>
                      <Button
                        size="small"
                        type="link"
                        icon={<ExportOutlined />}
                        className="!h-auto !p-0 !text-xs"
                        onClick={() => navigate(r.name === "m2m" ? "/m2m-proxies" : "/syncthing")}
                      >
                        {r.name === "m2m" ? "前往 M2M 管理页" : "前往 Syncthing 管理页"}
                      </Button>
                    </div>
                  )}
                </div>
              )
            })}
          </div>
        )
      ) : (
        <Table
          size="small"
          tableLayout="fixed"
          rowKey="name"
          loading={loading}
          dataSource={items}
          columns={columns}
          pagination={false}
          scroll={{ x: 960 }}
          locale={{ emptyText: "未安装或配置核心插件（m2m / udp2raw）" }}
        />
      )}
    </Card>
  )
}

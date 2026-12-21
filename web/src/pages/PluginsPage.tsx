import { useCallback, useMemo } from "react"
import { useSearchParams } from "react-router"
import { Alert, App as AntdApp, Button, Card, Col, Row, Space, Statistic, Table, Tag, Tooltip, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { CloudDownloadOutlined, EyeOutlined, ReloadOutlined } from "@ant-design/icons"
import { useMutation, useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { CorePluginItem, PluginSlotItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { CorePluginsCard } from "./plugins/CorePluginsCard"
import { PluginConfigDrawer } from "./plugins/PluginConfigDrawer"
import { PluginLogsCard } from "./plugins/PluginLogsCard"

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

export default function PluginsPage() {
  const { message } = AntdApp.useApp()
  const [searchParams, setSearchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const viewingSlotKey = searchParams.get("config")?.trim() || null

  const setViewingSlotKey = useCallback(
    (nextKey: string | null) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          if (nextKey) {
            params.set("config", nextKey)
          } else {
            params.delete("config")
          }
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  const pluginsQuery = useQuery({
    queryKey: ["plugins"],
    queryFn: ({ signal }) => debugApi.getPlugins({ signal }),
    enabled: Boolean(token) && !authRequired,
    retry: false,
    refetchInterval: !authRequired ? 3_000 : false,
  })

  // 兼容旧版手机端（/api/debug/plugins 未返回 core 字段时回退读取 /api/debug/m2m）
  const needM2mFallback = Boolean(pluginsQuery.data) && pluginsQuery.data?.core === undefined
  const m2mFallbackQuery = useQuery({
    queryKey: ["plugins-m2m-fallback"],
    queryFn: ({ signal }) => debugApi.getM2m({ signal }),
    enabled: Boolean(token) && !authRequired && needM2mFallback,
    retry: false,
    refetchInterval: !authRequired && needM2mFallback ? 5_000 : false,
  })

  const refreshConfigMutation = useMutation({
    mutationFn: (params?: { kind?: "input" | "output"; slot?: number }) =>
      debugApi.refreshPluginConfigs(params),
    onSuccess: (res) => {
      if (res.totalCount === 0) {
        message.info("当前没有配置 configUrl 的插件槽位")
      } else if (res.failedCount === 0) {
        message.success(`已更新 ${res.refreshedCount} 个插件配置并热下发`)
      } else {
        message.warning(`配置更新完成：成功 ${res.refreshedCount}，失败 ${res.failedCount}`)
      }
      void pluginsQuery.refetch()
    },
    onError: (err) => {
      message.error(err instanceof Error ? err.message : "刷新插件配置失败")
    },
  })

  const corePlugins = useMemo<CorePluginItem[]>(() => {
    if (pluginsQuery.data?.core) return pluginsQuery.data.core
    const m2m = m2mFallbackQuery.data
    if (!m2m || (!m2m.coreReady && !m2m.hasVpnConfig)) return []
    const running = m2m.runtimeStatus === "running"
    return [
      {
        name: "m2m",
        pluginName: "libm2m_plugin.so",
        installed: m2m.coreReady,
        loaded: running,
        running,
        runtimeStatus: m2m.runtimeStatus,
        statusMessage: m2m.statusMessage,
        activeCandidate: m2m.runningCandidateName ?? m2m.activeCandidateName,
        version: m2m.coreVersion,
        configuredUrl: "",
        installedPath: `files/plugins/m2m/${pluginsQuery.data?.abi ?? "arm64-v8a"}/libm2m_plugin.so`,
        installedSizeBytes: 0,
        installedModifiedMs: 0,
        boundComponents: m2m.candidates.map((c) => c.name),
        error: m2m.runtimeStatus === "error" ? m2m.statusMessage || "m2m 运行异常" : null,
      },
    ]
  }, [pluginsQuery.data, m2mFallbackQuery.data])

  const allSlots = useMemo<PluginSlotItem[]>(() => {
    const data = pluginsQuery.data
    if (!data) return []
    return [...data.input, ...data.output]
  }, [pluginsQuery.data])

  const hasRemoteConfigSlot = useMemo(() => allSlots.some((s) => Boolean(s.configUrl)), [allSlots])

  const viewingSlot = useMemo(
    () => allSlots.find((s) => `${s.kind}-${s.slot}` === viewingSlotKey) ?? null,
    [allSlots, viewingSlotKey],
  )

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
      title: "来源 / 配置 / 错误",
      key: "source",
      render: (_, r) => (
        <div className="flex flex-col gap-1 text-xs">
          {r.configuredUrl && (
            <Tooltip title={r.configuredUrl}>
              <div className="max-w-lg truncate opacity-85">{r.configuredUrl}</div>
            </Tooltip>
          )}
          {(r.configUrl || r.configCached) && (
            <div className="flex flex-col gap-0.5">
              <div className="flex flex-wrap items-center gap-2">
                <Tag color={r.configCached ? "processing" : "default"} className="!m-0 !text-[11px]">
                  {r.configCached
                    ? `配置已缓存 (${formatBytes(r.configSizeBytes ?? 0)})`
                    : "配置未缓存"}
                </Tag>
                {r.configUpdatedMs ? (
                  <span className="opacity-60">更新于 {formatUpdatedTime(r.configUpdatedMs)}</span>
                ) : null}
                <Button
                  size="small"
                  type="link"
                  icon={<EyeOutlined />}
                  className="!h-auto !p-0 !text-xs"
                  onClick={() => setViewingSlotKey(`${r.kind}-${r.slot}`)}
                >
                  查看配置
                </Button>
                {r.configUrl && (
                  <Button
                    size="small"
                    type="link"
                    icon={<CloudDownloadOutlined />}
                    className="!h-auto !p-0 !text-xs"
                    loading={refreshConfigMutation.isPending}
                    onClick={() => refreshConfigMutation.mutate({ kind: r.kind, slot: r.slot })}
                  >
                    更新配置
                  </Button>
                )}
              </div>
              {r.configUrl && (
                <Tooltip title={r.configUrl}>
                  <div className="max-w-lg truncate opacity-65">configUrl: {r.configUrl}</div>
                </Tooltip>
              )}
            </div>
          )}
          <Tooltip title={r.installedPath}>
            <div className="max-w-lg truncate opacity-50">{r.installedPath}</div>
          </Tooltip>
          {r.error && <Typography.Text type="danger">{r.error}</Typography.Text>}
          {r.configError && <Typography.Text type="danger">{r.configError}</Typography.Text>}
        </div>
      ),
    },
  ]

  const summary = pluginsQuery.data?.summary

  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          插件状态与日志
          {pluginsQuery.data?.abi && (
            <Tag color="geekblue" className="ml-2 align-middle">
              ABI: {pluginsQuery.data.abi}
            </Tag>
          )}
        </Typography.Title>
        <Space size={8}>
          {hasRemoteConfigSlot && (
            <Button
              size="small"
              type="primary"
              ghost
              icon={<CloudDownloadOutlined />}
              loading={refreshConfigMutation.isPending}
              onClick={() => refreshConfigMutation.mutate(undefined)}
            >
              更新插件配置
            </Button>
          )}
          <Button
            size="small"
            icon={<ReloadOutlined />}
            loading={pluginsQuery.isFetching}
            onClick={() => void pluginsQuery.refetch()}
          >
            刷新状态
          </Button>
        </Space>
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

      <CorePluginsCard
        items={corePlugins}
        loading={pluginsQuery.isPending || (pluginsQuery.isFetching && corePlugins.length === 0)}
      />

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

      <PluginConfigDrawer
        slotItem={viewingSlot}
        refreshing={refreshConfigMutation.isPending}
        onClose={() => setViewingSlotKey(null)}
        onRefreshRemote={async (item) => {
          await refreshConfigMutation.mutateAsync({ kind: item.kind, slot: item.slot })
        }}
      />
    </div>
  )
}

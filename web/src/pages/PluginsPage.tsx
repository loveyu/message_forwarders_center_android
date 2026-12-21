import { useCallback, useMemo } from "react"
import { useSearchParams } from "react-router"
import { Alert, App as AntdApp, Button, Card, Col, Row, Space, Statistic, Tag, Typography } from "antd"
import { CloudDownloadOutlined, ReloadOutlined } from "@ant-design/icons"
import { useMutation, useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { CorePluginItem, PluginSlotItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { CorePluginsCard } from "./plugins/CorePluginsCard"
import { PluginConfigDrawer } from "./plugins/PluginConfigDrawer"
import { PluginLogsCard } from "./plugins/PluginLogsCard"
import { PluginSlotsCard } from "./plugins/PluginSlotsCard"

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

  const summary = pluginsQuery.data?.summary
  const refreshingSlotKey: string | "ALL" | null = !refreshConfigMutation.isPending
    ? null
    : refreshConfigMutation.variables?.kind != null &&
        refreshConfigMutation.variables?.slot != null
      ? `${refreshConfigMutation.variables.kind}-${refreshConfigMutation.variables.slot}`
      : "ALL"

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
              styles={
                (summary?.totalErrors ?? 0) > 0 ? { content: { color: "#cf1322" } } : undefined
              }
            />
          </Card>
        </Col>
      </Row>

      {pluginsQuery.isError && (
        <Alert
          type="error"
          showIcon
          title="加载插件状态失败"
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

      <PluginSlotsCard
        slots={allSlots}
        loading={pluginsQuery.isPending || (pluginsQuery.isFetching && allSlots.length === 0)}
        refreshingSlotKey={refreshingSlotKey}
        onViewConfig={setViewingSlotKey}
        onRefreshSlotConfig={(params) => refreshConfigMutation.mutate(params)}
      />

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

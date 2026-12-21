import { useCallback, useMemo, useState } from "react"
import { useSearchParams } from "react-router"
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Popconfirm,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
} from "antd"
import type { ColumnsType } from "antd/es/table"
import {
  CloudDownloadOutlined,
  CodeOutlined,
  DeleteOutlined,
  EditOutlined,
  PlayCircleOutlined,
  PlusOutlined,
  ReloadOutlined,
  WifiOutlined,
} from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { ScriptDetailData, ScriptRunData, ScriptSummaryItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { extractScriptRunFromError } from "@/components/quickjsLanguage"
import { ScriptEditorDrawer } from "./scripts/ScriptEditorDrawer"
import { ScriptLogsCard } from "./scripts/ScriptLogsCard"

const SOURCE_LABELS: Record<ScriptSummaryItem["source"], { color: string; text: string }> = {
  config: { color: "blue", text: "主配置" },
  local: { color: "cyan", text: "本地脚本" },
  override: { color: "gold", text: "本地覆盖" },
}

function formatBytes(bytes: number): string {
  if (!bytes) return "-"
  if (bytes < 1024) return `${bytes} B`
  return `${(bytes / 1024).toFixed(1)} KB`
}

export default function ScriptsPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const [searchParams, setSearchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const editName = searchParams.get("edit")?.trim() || null
  const createMode = !editName && searchParams.get("create") === "1"
  const drawerOpen = Boolean(editName) || createMode
  const drawerMode: "create" | "edit" = editName ? "edit" : "create"
  const [lastRun, setLastRun] = useState<{ name: string; result: ScriptRunData } | null>(null)

  const updateDrawerParams = useCallback(
    (next: { edit?: string | null; create?: boolean }) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          params.delete("edit")
          params.delete("create")
          if (next.edit) {
            params.set("edit", next.edit)
          } else if (next.create) {
            params.set("create", "1")
          }
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  const scriptsQuery = useQuery({
    queryKey: ["scripts"],
    queryFn: ({ signal }) => debugApi.getScripts({ signal }),
    enabled: Boolean(token) && !authRequired,
    retry: false,
    refetchInterval: !authRequired ? 5_000 : false,
  })

  const wifiQuery = useQuery({
    queryKey: ["wifi-status"],
    queryFn: ({ signal }) => debugApi.getWifiStatus({ signal }),
    enabled: Boolean(token) && !authRequired,
    retry: false,
    refetchInterval: !authRequired ? 5_000 : false,
  })

  const items = useMemo<ScriptSummaryItem[]>(() => {
    const data = scriptsQuery.data
    if (!data) return []
    if (data.items) return data.items
    // 兼容旧版手机端（仅返回 scripts + rules）
    const ruleMap = new Map(data.rules.map((r) => [r.name, r]))
    const names = Array.from(new Set([...data.scripts, ...data.rules.map((r) => r.name)])).sort()
    return names.map((name) => {
      const r = ruleMap.get(name)
      const ssids = r?.ssids ?? (r?.ssid ? r.ssid.split(",").map((s) => s.trim()).filter(Boolean) : [])
      return {
        name,
        source: "local",
        enabled: r?.enabled ?? true,
        events: r?.events ?? [],
        ssid: r?.ssid,
        ssids,
        wifiGroups: r?.wifiGroups ?? [],
        captivePortalOnly: r?.captivePortalOnly ?? false,
        timeoutMs: r?.timeoutMs ?? 10_000,
        hasConfig: false,
        sizeBytes: 0,
      }
    })
  }, [scriptsQuery.data])

  const detailQuery = useQuery({
    queryKey: ["script-detail", editName],
    queryFn: ({ signal }) => debugApi.getScriptDetail(editName!, { signal }),
    enabled: Boolean(token) && !authRequired && Boolean(editName),
    retry: false,
    refetchOnWindowFocus: false,
  })

  const editingDetail = useMemo<ScriptDetailData | null>(() => {
    if (!editName) return null
    if (detailQuery.data && typeof detailQuery.data.content === "string") {
      return detailQuery.data
    }
    const fallbackItem = items.find((i) => i.name === editName)
    return {
      name: editName,
      source: fallbackItem?.source ?? "local",
      content: "",
      timeoutMs: fallbackItem?.timeoutMs ?? 10_000,
      config: null,
      contentUrl: fallbackItem?.contentUrl,
      remoteCached: fallbackItem?.remoteCached,
      remoteUpdatedMs: fallbackItem?.remoteUpdatedMs,
      remoteError: fallbackItem?.remoteError,
      rule: {
        name: editName,
        enabled: fallbackItem?.enabled ?? true,
        events: fallbackItem?.events ?? [],
        ssid: fallbackItem?.ssid,
        ssids: fallbackItem?.ssids ?? [],
        wifiGroups: fallbackItem?.wifiGroups ?? [],
        captivePortalOnly: fallbackItem?.captivePortalOnly ?? false,
        timeoutMs: fallbackItem?.timeoutMs,
      },
    }
  }, [editName, detailQuery.data, items])

  const detailError = useMemo<string | null>(() => {
    if (!editName) return null
    if (detailQuery.isError) {
      return detailQuery.error instanceof Error ? detailQuery.error.message : "读取源码失败"
    }
    if (detailQuery.data && typeof detailQuery.data.content !== "string") {
      return "设备端尚未升级到支持按名称读取源码的版本"
    }
    return null
  }, [editName, detailQuery.isError, detailQuery.error, detailQuery.data])

  const runMutation = useMutation({
    mutationFn: (name: string) => debugApi.runScript({ name, timeoutMs: 20_000 }),
    onSuccess: (res, name) => {
      setLastRun({ name, result: res })
      if (res.scriptOk) {
        message.success(`脚本「${name}」运行成功 (${res.durationMs}ms)`)
      } else {
        message.warning(`脚本「${name}」执行失败：${res.error ?? "未知错误"}`)
      }
    },
    onError: (err, name) => {
      const extracted = extractScriptRunFromError(err)
      if (extracted) {
        setLastRun({ name, result: extracted })
        message.warning(`脚本「${name}」执行失败：${extracted.error ?? "未知错误"}`)
      } else {
        message.error(`脚本「${name}」调用失败：${err instanceof Error ? err.message : String(err)}`)
      }
    },
  })

  const deleteMutation = useMutation({
    mutationFn: (name: string) => debugApi.deleteScript(name),
    onSuccess: (_, name) => {
      message.success(`已删除本地脚本「${name}」`)
      if (editName === name) updateDrawerParams({})
      void scriptsQuery.refetch()
      void queryClient.invalidateQueries({ queryKey: ["script-detail", name] })
    },
    onError: (err) => {
      message.error(err instanceof Error ? err.message : "删除失败")
    },
  })

  const refreshRemoteMutation = useMutation({
    mutationFn: (name?: string) => debugApi.refreshScripts(name),
    onSuccess: (res, name) => {
      if (res.failedCount === 0 && res.refreshedCount > 0) {
        message.success(
          name ? `远端脚本「${name}」拉取成功` : `已刷新 ${res.refreshedCount} 个远端脚本`,
        )
      } else if (res.totalCount === 0) {
        message.info("当前没有配置 contentUrl 的远端脚本")
      } else {
        const errItem = res.items.find((i) => !i.success)
        message.warning(
          `远端脚本刷新完成：成功 ${res.refreshedCount}，失败 ${res.failedCount}` +
            (errItem?.error ? `（${errItem.name}: ${errItem.error}）` : ""),
        )
      }
      void scriptsQuery.refetch()
      if (name) {
        void queryClient.invalidateQueries({ queryKey: ["script-detail", name] })
      } else {
        void queryClient.invalidateQueries({ queryKey: ["script-detail"] })
      }
    },
    onError: (err) => {
      message.error(err instanceof Error ? err.message : "拉取远端脚本失败")
    },
  })

  const hasRemoteScripts = useMemo(() => items.some((i) => Boolean(i.contentUrl)), [items])

  const openCreate = () => updateDrawerParams({ create: true })
  const openEdit = (item: ScriptSummaryItem) => updateDrawerParams({ edit: item.name })

  const columns: ColumnsType<ScriptSummaryItem> = [
    {
      title: "脚本名称",
      key: "name",
      width: 210,
      render: (_, r) => (
        <Space size={6} wrap>
          <CodeOutlined className="opacity-65" />
          <Typography.Text strong>{r.name}</Typography.Text>
          <Tag color={SOURCE_LABELS[r.source].color} className="!m-0">
            {SOURCE_LABELS[r.source].text}
            {r.contentUrl ? " · URL" : ""}
          </Tag>
          {r.contentUrl && r.remoteError && (
            <Tooltip title={`远端拉取失败：${r.remoteError}`}>
              <Tag color="error" className="!m-0">
                拉取异常
              </Tag>
            </Tooltip>
          )}
          {r.contentUrl && !r.remoteError && !r.remoteCached && r.source === "config" && (
            <Tooltip title={r.contentUrl}>
              <Tag color="warning" className="!m-0">
                未缓存
              </Tag>
            </Tooltip>
          )}
        </Space>
      ),
    },
    {
      title: "状态",
      key: "enabled",
      width: 100,
      render: (_, r) => (
        <Tag color={r.enabled ? "success" : "default"}>{r.enabled ? "已启用" : "已禁用"}</Tag>
      ),
    },
    {
      title: "触发事件",
      key: "events",
      width: 250,
      render: (_, r) =>
        r.events.length === 0 ? (
          <Typography.Text type="secondary">全部 WiFi 事件</Typography.Text>
        ) : (
          <Space size={4} wrap>
            {r.events.map((ev) => (
              <Tag key={ev} className="!m-0">
                {ev}
              </Tag>
            ))}
          </Space>
        ),
    },
    {
      title: "触发条件",
      key: "condition",
      width: 240,
      render: (_, r) => {
        const groups = r.wifiGroups ?? []
        const ssids =
          r.ssids ?? (r.ssid ? r.ssid.split(",").map((s) => s.trim()).filter(Boolean) : [])
        const empty = !r.captivePortalOnly && groups.length === 0 && ssids.length === 0 && !r.hasConfig
        return (
          <Space size={4} wrap>
            {r.captivePortalOnly && (
              <Tag color="orange" className="!m-0">
                仅 Captive Portal
              </Tag>
            )}
            {groups.map((g) => (
              <Tag key={`g:${g}`} color="cyan" className="!m-0">
                分组: {g}
              </Tag>
            ))}
            {ssids.map((s) => (
              <Tag key={`s:${s}`} color="purple" className="!m-0">
                SSID: {s}
              </Tag>
            ))}
            {r.hasConfig && (
              <Tag color="geekblue" className="!m-0">
                含 config
              </Tag>
            )}
            {empty && <Typography.Text type="secondary">-</Typography.Text>}
          </Space>
        )
      },
    },
    {
      title: "大小 / 超时",
      key: "meta",
      width: 130,
      render: (_, r) => (
        <Typography.Text type="secondary" className="text-xs">
          {formatBytes(r.sizeBytes)} · {(r.timeoutMs / 1000).toFixed(0)}s
        </Typography.Text>
      ),
    },
    {
      title: "操作",
      key: "actions",
      width: 200,
      render: (_, r) => (
        <Space size={4}>
          <Button
            size="small"
            type="link"
            icon={<PlayCircleOutlined />}
            className="!px-1"
            loading={runMutation.isPending && runMutation.variables === r.name}
            onClick={() => runMutation.mutate(r.name)}
          >
            试跑
          </Button>
          <Button
            size="small"
            type="link"
            icon={<EditOutlined />}
            className="!px-1"
            onClick={() => openEdit(r)}
          >
            编辑
          </Button>
          {r.contentUrl && (
            <Tooltip title={`重新拉取远端脚本：${r.contentUrl}`}>
              <Button
                size="small"
                type="link"
                icon={<CloudDownloadOutlined />}
                className="!px-1"
                loading={refreshRemoteMutation.isPending && refreshRemoteMutation.variables === r.name}
                onClick={() => refreshRemoteMutation.mutate(r.name)}
              >
                拉取
              </Button>
            </Tooltip>
          )}
          {r.source !== "config" && (
            <Popconfirm
              title={
                r.source === "override"
                  ? `清除「${r.name}」的本地覆盖并恢复为主配置版本？`
                  : `确认删除本地脚本「${r.name}」？`
              }
              onConfirm={() => deleteMutation.mutate(r.name)}
            >
              <Button size="small" type="link" danger icon={<DeleteOutlined />} className="!px-1">
                {r.source === "override" ? "重置" : "删除"}
              </Button>
            </Popconfirm>
          )}
        </Space>
      ),
    },
  ]

  const currentWifi = wifiQuery.data?.current

  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          动态脚本（QuickJS）
        </Typography.Title>
        <Space size={8}>
          <Button size="small" type="primary" icon={<PlusOutlined />} onClick={openCreate}>
            新建脚本
          </Button>
          {hasRemoteScripts && (
            <Button
              size="small"
              icon={<CloudDownloadOutlined />}
              loading={refreshRemoteMutation.isPending && !refreshRemoteMutation.variables}
              onClick={() => refreshRemoteMutation.mutate(undefined)}
            >
              拉取远端脚本
            </Button>
          )}
          <Button
            size="small"
            icon={<ReloadOutlined />}
            loading={scriptsQuery.isFetching || wifiQuery.isFetching}
            onClick={() => {
              void scriptsQuery.refetch()
              void wifiQuery.refetch()
            }}
          >
            刷新
          </Button>
        </Space>
      </div>

      <Card size="small">
        <Space wrap size={12} className="text-xs">
          <Space size={6}>
            <WifiOutlined />
            <Typography.Text strong>当前 WiFi 监听器状态：</Typography.Text>
          </Space>
          {currentWifi ? (
            <>
              <Tag color={currentWifi.validated ? "success" : "warning"} className="!m-0">
                {currentWifi.validated ? "已验证 (VALIDATED)" : "未验证"}
              </Tag>
              {currentWifi.captivePortal && (
                <Tag color="error" className="!m-0">
                  CAPTIVE_PORTAL
                </Tag>
              )}
              <span>SSID: {currentWifi.ssid ?? "unknown"}</span>
              <span>BSSID: {currentWifi.bssid ?? "-"}</span>
              <span>IP: {currentWifi.ip ?? "-"}</span>
            </>
          ) : (
            <Typography.Text type="secondary">当前无活跃 WiFi 连接</Typography.Text>
          )}
        </Space>
      </Card>

      {scriptsQuery.isError && (
        <Alert
          type="error"
          showIcon
          message="加载脚本列表失败"
          description={scriptsQuery.error instanceof Error ? scriptsQuery.error.message : "请求失败"}
        />
      )}

      <Card size="small" title={`已注册脚本 (${items.length})`}>
        <Table
          size="small"
          rowKey="name"
          loading={scriptsQuery.isPending}
          dataSource={items}
          columns={columns}
          pagination={false}
          scroll={{ x: 860 }}
          locale={{ emptyText: "尚未配置或保存任何动态脚本" }}
        />
      </Card>

      {lastRun && (
        <Card
          size="small"
          title={
            <Space size={8}>
              <span>最近一次试跑：{lastRun.name}</span>
              <Tag color={lastRun.result.scriptOk ? "success" : "error"} className="!m-0">
                {lastRun.result.scriptOk ? "成功" : "失败"}
              </Tag>
              <Typography.Text type="secondary" className="text-xs">
                {lastRun.result.durationMs} ms
              </Typography.Text>
            </Space>
          }
          extra={
            <Button size="small" type="link" onClick={() => setLastRun(null)}>
              关闭
            </Button>
          }
        >
          <div className="flex flex-col gap-2 text-xs">
            {lastRun.result.error && (
              <Alert type="error" showIcon message={lastRun.result.error} />
            )}
            {lastRun.result.output != null && (
              <pre className="mono m-0 max-h-40 overflow-auto rounded bg-black/[0.03] p-2 dark:bg-white/[0.04]">
                {lastRun.result.output}
              </pre>
            )}
            {lastRun.result.logs.length > 0 && (
              <pre className="mono m-0 max-h-40 overflow-auto rounded bg-black/[0.03] p-2 dark:bg-white/[0.04]">
                {lastRun.result.logs.join("\n")}
              </pre>
            )}
          </div>
        </Card>
      )}

      <ScriptLogsCard scriptNames={items.map((i) => i.name)} />

      <ScriptEditorDrawer
        open={drawerOpen}
        mode={drawerMode}
        loadingDetail={Boolean(editName) && detailQuery.isFetching && !detailQuery.data}
        detailLoaded={Boolean(editName) && Boolean(detailQuery.data)}
        detail={editingDetail}
        detailError={detailError}
        availableNetworkGroups={scriptsQuery.data?.networkGroups ?? []}
        refreshingRemote={
          refreshRemoteMutation.isPending &&
          (!refreshRemoteMutation.variables || refreshRemoteMutation.variables === editName)
        }
        onRefreshRemote={(target) => refreshRemoteMutation.mutate(target)}
        onClose={() => updateDrawerParams({})}
        onSaved={(savedName) => {
          updateDrawerParams({})
          void scriptsQuery.refetch()
          void queryClient.invalidateQueries({ queryKey: ["script-detail", savedName] })
        }}
      />
    </div>
  )
}

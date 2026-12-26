import { useCallback, useEffect, useMemo, useRef, useState } from "react"
import { useSearchParams } from "react-router"
import { Alert, App as AntdApp, Button, Input, Space, Switch, Tag, Typography } from "antd"
import { PlayCircleOutlined, PlusOutlined } from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { AppCheckRunData, AppCheckTarget, AppMonitorTargetSnapshot } from "@/core/api/toolsTypes"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"
import { AppCheckTargetModal } from "./AppCheckTargetModal"
import { AppCheckResultList, OngoingAppList } from "./AppCheckViews"
import { AppMonitorList, type AppMonitorActionType } from "./AppMonitorViews"

export function AppCheckTab() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const [searchParams, setSearchParams] = useSearchParams()
  const isMobile = useIsMobile()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const [runData, setRunData] = useState<AppCheckRunData | null>(null)
  const [busyMonitorKey, setBusyMonitorKey] = useState<string | null>(null)
  const [hideSystemApps, setHideSystemApps] = useState(true)
  const [ongoingQuery, setOngoingQuery] = useState("")
  const reqIdRef = useRef(0)

  const isAppCheckTab = searchParams.get("tab") === "app-check"
  const editId = isAppCheckTab ? searchParams.get("edit")?.trim() || null : null
  const createMode = isAppCheckTab && !editId && searchParams.get("create") === "1"

  // 轻量读取目标配置，确保刷新 /tools?tab=app-check&edit=<id> 时立即弹出编辑框而不必等待完整检查完成
  const targetsQuery = useQuery({
    queryKey: ["app-check-targets"],
    queryFn: ({ signal }) => debugApi.listAppCheckTargets({ signal }),
    enabled: Boolean(token) && !authRequired && isAppCheckTab,
    retry: false,
  })

  const monitorsQuery = useQuery({
    queryKey: ["app-check-monitors"],
    queryFn: ({ signal }) => debugApi.listAppMonitors({ signal }),
    enabled: Boolean(token) && !authRequired && isAppCheckTab,
    retry: false,
  })

  const editing = useMemo<AppCheckTarget | null>(() => {
    if (!editId) return null
    return (
      targetsQuery.data?.targets.find((t) => t.id === editId) ??
      runData?.results.find((r) => r.target.id === editId)?.target ??
      null
    )
  }, [editId, targetsQuery.data, runData])

  const modalOpen = createMode || Boolean(editing)

  const updateModalParams = useCallback(
    (next: { edit?: string | null; create?: boolean }) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          params.delete("edit")
          params.delete("create")
          if (next.edit) {
            params.set("tab", "app-check")
            params.set("edit", next.edit)
          } else if (next.create) {
            params.set("tab", "app-check")
            params.set("create", "1")
          }
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  const runMutation = useMutation({
    mutationFn: async () => {
      const reqId = ++reqIdRef.current
      const res = await debugApi.runAppCheck({ includeDisabled: true })
      return { reqId, res }
    },
    onSuccess: ({ reqId, res }) => {
      if (reqId === reqIdRef.current) setRunData(res)
      void queryClient.invalidateQueries({ queryKey: ["app-check-monitors"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "执行检查失败"),
  })

  useEffect(() => {
    if (!editId || !targetsQuery.isSuccess) return
    const exists =
      targetsQuery.data.targets.some((t) => t.id === editId) ||
      Boolean(runData?.results.some((r) => r.target.id === editId))
    if (!exists) {
      updateModalParams({})
    }
  }, [editId, targetsQuery.isSuccess, targetsQuery.data, runData, updateModalParams])

  const saveMutation = useMutation({
    mutationFn: (payload: Partial<AppCheckTarget>) => debugApi.upsertAppCheckTarget(payload),
    onSuccess: () => {
      updateModalParams({})
      message.success("已保存检查项")
      void queryClient.invalidateQueries({ queryKey: ["app-check-targets"] })
      runMutation.mutate()
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "保存失败"),
  })

  const deleteMutation = useMutation({
    mutationFn: (id: string) => debugApi.deleteAppCheckTarget(id),
    onSuccess: (_, id) => {
      if (editId === id) updateModalParams({})
      message.success("已删除")
      void queryClient.invalidateQueries({ queryKey: ["app-check-targets"] })
      runMutation.mutate()
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "删除失败"),
  })

  const handleMonitorAction = async (
    target: AppMonitorTargetSnapshot,
    action: AppMonitorActionType,
  ) => {
    const key = `${target.inputName}:${target.id}`
    setBusyMonitorKey(key)
    try {
      await debugApi.runAppMonitorAction({
        inputName: target.inputName,
        targetId: target.id,
        action,
      })
      const label =
        action === "recheck"
          ? "已完成重新检查"
          : action === "clear_snooze"
            ? "已解除暂缓静音"
            : "已在设备触发测试弹窗"
      message.success(label)
      void queryClient.invalidateQueries({ queryKey: ["app-check-monitors"] })
    } catch (err) {
      message.error(err instanceof Error ? err.message : "执行监控动作失败")
    } finally {
      setBusyMonitorKey(null)
    }
  }

  const initialCheckedRef = useRef(false)
  useEffect(() => {
    if (!token || authRequired || initialCheckedRef.current) return
    initialCheckedRef.current = true
    runMutation.mutate()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [token, authRequired])

  const openEditor = (target: AppCheckTarget | null) => {
    if (target) {
      updateModalParams({ edit: target.id })
    } else {
      updateModalParams({ create: true })
    }
  }

  const existingPkgs = new Set((runData?.results ?? []).map((r) => r.target.packageName))
  const allOngoing = useMemo(() => runData?.ongoingApps ?? [], [runData])
  const hiddenSystemCount = useMemo(
    () => allOngoing.filter((a) => a.systemApp).length,
    [allOngoing],
  )
  const visibleOngoing = useMemo(() => {
    const q = ongoingQuery.trim().toLowerCase()
    return allOngoing.filter((app) => {
      if (hideSystemApps && app.systemApp) return false
      if (!q) return true
      return (
        app.appName.toLowerCase().includes(q) ||
        app.packageName.toLowerCase().includes(q) ||
        app.titles.some((t) => t.toLowerCase().includes(q))
      )
    })
  }, [allOngoing, hideSystemApps, ongoingQuery])

  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Space wrap size="small">
          <Button
            type="primary"
            size="small"
            icon={<PlayCircleOutlined />}
            loading={runMutation.isPending}
            onClick={() => runMutation.mutate()}
          >
            执行检查
          </Button>
          <Button size="small" icon={<PlusOutlined />} onClick={() => openEditor(null)}>
            新增检查项
          </Button>
        </Space>
        {runData && (
          <Space size={6} wrap className="text-xs">
            <Tag color={runData.notificationServiceConnected ? "green" : "orange"} className="!m-0">
              通知监听 {runData.notificationServiceConnected ? "已连接" : "未连接"}
            </Tag>
            <Tag className="!m-0">时间 {new Date(runData.checkedAtMs).toLocaleTimeString()}</Tag>
          </Space>
        )}
      </div>

      {runData && !runData.notificationAccessEnabled && (
        <Alert
          type="warning"
          showIcon
          title="手机未开启本应用的「通知使用权」，无法读取常驻前台通知（包安装/强停/文件/TCP 探针仍可用）。"
        />
      )}

      {runData &&
        runData.storagePermissionGranted === false &&
        runData.results.some((r) => Boolean(r.target.filePathTemplate)) && (
          <Alert
            type="warning"
            showIcon
            title="手机未授予「所有文件访问权限」，无法读取外部存储中的目标文件，请在手机系统设置中开启。"
          />
        )}

      {(monitorsQuery.data?.targets?.length ?? 0) > 0 && (
        <div className="flex flex-col gap-2">
          <Typography.Text strong className="text-xs">
            配置托管监控 ({monitorsQuery.data?.targets.length ?? 0} · 主配置 YAML 只读)
          </Typography.Text>
          <AppMonitorList
            targets={monitorsQuery.data?.targets ?? []}
            isMobile={isMobile}
            busyKey={busyMonitorKey}
            onAction={handleMonitorAction}
          />
        </div>
      )}

      {runData && runData.results.length === 0 && (monitorsQuery.data?.targets?.length ?? 0) === 0 && (
        <Alert
          type="info"
          showIcon
          title="当前检查清单为空。点击「新增检查项」自定义监控目标，或从下方「当前持有常驻通知的应用」一键加入。"
        />
      )}

      {runData && (
        <AppCheckResultList
          results={runData.results}
          isMobile={isMobile}
          onToggleEnabled={(target) =>
            saveMutation.mutate({ ...target, enabled: !target.enabled })
          }
          onEdit={openEditor}
          onDelete={(id) => deleteMutation.mutate(id)}
        />
      )}

      <div className="flex flex-col gap-2">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <Space size={8} wrap>
            <Typography.Text strong className="text-xs">
              当前持有常驻通知的应用 ({visibleOngoing.length}/{allOngoing.length})
            </Typography.Text>
            <Space size={4}>
              <Switch size="small" checked={hideSystemApps} onChange={setHideSystemApps} />
              <Typography.Text type="secondary" className="text-xs">
                隐藏系统应用{hiddenSystemCount > 0 ? ` (${hiddenSystemCount})` : ""}
              </Typography.Text>
            </Space>
          </Space>
          <Input.Search
            allowClear
            size="small"
            placeholder="筛选应用名 / 包名 / 通知"
            value={ongoingQuery}
            onChange={(e) => setOngoingQuery(e.target.value)}
            className={isMobile ? "!w-full" : "!w-56"}
          />
        </div>

        <OngoingAppList
          apps={visibleOngoing}
          existingPkgs={existingPkgs}
          isMobile={isMobile}
          onQuickAdd={(app) =>
            saveMutation.mutate({
              name: app.appName,
              packageName: app.packageName,
              checkNotification: true,
              enabled: true,
            })
          }
        />
      </div>

      <AppCheckTargetModal
        open={modalOpen}
        editing={editing}
        confirmLoading={saveMutation.isPending}
        onCancel={() => updateModalParams({})}
        onSubmit={(payload) => saveMutation.mutate(payload)}
      />
    </div>
  )
}

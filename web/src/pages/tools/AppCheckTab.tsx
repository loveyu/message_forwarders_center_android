import { useEffect, useMemo, useRef, useState } from "react"
import { Alert, App as AntdApp, Button, Input, Space, Switch, Tag, Typography } from "antd"
import { PlayCircleOutlined, PlusOutlined } from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { AppCheckRunData, AppCheckTarget } from "@/core/api/toolsTypes"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { AppCheckTargetModal } from "./AppCheckTargetModal"
import { AppCheckResultList, OngoingAppList } from "./AppCheckViews"

export function AppCheckTab() {
  const { message } = AntdApp.useApp()
  const isMobile = useIsMobile()
  const [runData, setRunData] = useState<AppCheckRunData | null>(null)
  const [modalOpen, setModalOpen] = useState(false)
  const [editing, setEditing] = useState<AppCheckTarget | null>(null)
  const [hideSystemApps, setHideSystemApps] = useState(true)
  const [ongoingQuery, setOngoingQuery] = useState("")
  const reqIdRef = useRef(0)

  const runMutation = useMutation({
    mutationFn: async () => {
      const reqId = ++reqIdRef.current
      const res = await debugApi.runAppCheck({ includeDisabled: true })
      return { reqId, res }
    },
    onSuccess: ({ reqId, res }) => {
      if (reqId === reqIdRef.current) setRunData(res)
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "执行检查失败"),
  })

  const saveMutation = useMutation({
    mutationFn: (payload: Partial<AppCheckTarget>) => debugApi.upsertAppCheckTarget(payload),
    onSuccess: () => {
      setModalOpen(false)
      setEditing(null)
      message.success("已保存检查项")
      runMutation.mutate()
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "保存失败"),
  })

  const deleteMutation = useMutation({
    mutationFn: (id: string) => debugApi.deleteAppCheckTarget(id),
    onSuccess: () => {
      message.success("已删除")
      runMutation.mutate()
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "删除失败"),
  })

  useEffect(() => {
    runMutation.mutate()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const openEditor = (target: AppCheckTarget | null) => {
    setEditing(target)
    setModalOpen(true)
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
    <div className="space-y-4">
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

      {runData && runData.results.length === 0 && (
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
          onEdit={openEditor}
          onDelete={(id) => deleteMutation.mutate(id)}
        />
      )}

      <div className="space-y-2">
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
        onCancel={() => setModalOpen(false)}
        onSubmit={(payload) => saveMutation.mutate(payload)}
      />
    </div>
  )
}

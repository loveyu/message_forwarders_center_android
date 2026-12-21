import { useEffect, useRef, useState } from "react"
import { Alert, App as AntdApp, Col, Row, Typography } from "antd"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import { useAppStore } from "@/core/store/app"
import { AppRuntimeSettingsCard } from "./settings/AppRuntimeSettingsCard"
import { LogAndMaintenanceCard } from "./settings/LogAndMaintenanceCard"
import { ViteProxyCard } from "./settings/ViteProxyCard"

export default function SettingsPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const [extendMinutes, setExtendMinutes] = useState<number>(60)
  const [maxLogLinesDraft, setMaxLogLinesDraft] = useState<number | null>(null)
  const [traceMaxDraft, setTraceMaxDraft] = useState<number | null>(null)
  const maxLogLinesFocusedRef = useRef(false)
  const traceMaxFocusedRef = useRef(false)

  const settingsQ = useQuery({
    queryKey: ["settings"],
    queryFn: ({ signal }) => debugApi.getSettings({ signal }),
    enabled: Boolean(token) && !authRequired,
  })

  const s = settingsQ.data
  const serverMaxLogLines = s?.maxLogLines
  const serverTraceMax = s?.debugTraceMaxRecords ?? 500

  useEffect(() => {
    if (serverMaxLogLines !== undefined && !maxLogLinesFocusedRef.current) {
      setMaxLogLinesDraft(serverMaxLogLines)
    }
  }, [serverMaxLogLines])

  useEffect(() => {
    if (s !== undefined && !traceMaxFocusedRef.current) {
      setTraceMaxDraft(serverTraceMax)
    }
  }, [s, serverTraceMax])

  const patchMutation = useMutation({
    mutationFn: (patch: Record<string, unknown>) => debugApi.updateSettings(patch),
    onSuccess: (res) => {
      queryClient.setQueryData(["settings"], res.settings)
      setMaxLogLinesDraft(res.settings.maxLogLines)
      setTraceMaxDraft(res.settings.debugTraceMaxRecords ?? 500)
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      message.success(`已更新: ${res.updated.join(", ")}`)
    },
    onError: (err) => {
      if (s) {
        setMaxLogLinesDraft(s.maxLogLines)
        setTraceMaxDraft(s.debugTraceMaxRecords ?? 500)
      }
      message.error(err instanceof Error ? err.message : "更新设置失败")
    },
  })

  const actionMutation = useMutation({
    mutationFn: ({ action, extra }: { action: string; extra?: Record<string, unknown> }) =>
      debugApi.runAction(action, extra),
    onSuccess: (_, vars) => {
      message.success(`已执行: ${vars.action}`)
      void queryClient.invalidateQueries({ queryKey: ["settings"] })
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["backups"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "操作失败"),
  })

  const patchingKey = patchMutation.isPending
    ? Object.keys(patchMutation.variables ?? {})[0]
    : undefined
  const patchBusy = patchMutation.isPending
  const actionBusy = actionMutation.isPending
  const runningAction = actionBusy ? actionMutation.variables?.action : undefined

  const commitMaxLogLines = () => {
    maxLogLinesFocusedRef.current = false
    if (!s) return
    const next = maxLogLinesDraft == null ? NaN : Math.trunc(maxLogLinesDraft)
    if (!Number.isFinite(next) || next < 100 || next > 20000) {
      setMaxLogLinesDraft(s.maxLogLines)
      return
    }
    setMaxLogLinesDraft(next)
    if (next !== s.maxLogLines) {
      patchMutation.mutate({ maxLogLines: next })
    }
  }

  const commitTraceMax = () => {
    traceMaxFocusedRef.current = false
    if (!s) return
    const next = traceMaxDraft == null ? NaN : Math.trunc(traceMaxDraft)
    if (!Number.isFinite(next) || next < 50 || next > 5000) {
      setTraceMaxDraft(serverTraceMax)
      return
    }
    setTraceMaxDraft(next)
    if (next !== serverTraceMax) {
      patchMutation.mutate({ debugTraceMaxRecords: next })
    }
  }

  return (
    <div className="flex flex-col gap-4">
      <Typography.Title level={4} className="!mb-0">
        系统设置
      </Typography.Title>

      {settingsQ.isError && (
        <Alert
          type="error"
          showIcon
          title="读取设备系统设置失败"
          description={settingsQ.error instanceof Error ? settingsQ.error.message : "未知错误"}
        />
      )}

      <ViteProxyCard />

      <Row gutter={[12, 12]}>
        <Col xs={24} lg={12}>
          <AppRuntimeSettingsCard
            settings={s}
            loading={settingsQ.isLoading}
            patchingKey={patchingKey}
            patchBusy={patchBusy}
            onPatch={(patch) => patchMutation.mutate(patch)}
          />
        </Col>

        <Col xs={24} lg={12}>
          <LogAndMaintenanceCard
            settings={s}
            loading={settingsQ.isLoading}
            patchingKey={patchingKey}
            patchBusy={patchBusy}
            actionBusy={actionBusy}
            runningAction={runningAction}
            extendMinutes={extendMinutes}
            maxLogLinesValue={maxLogLinesDraft}
            traceMaxValue={traceMaxDraft}
            onExtendMinutesChange={setExtendMinutes}
            onMaxLogLinesFocus={() => {
              maxLogLinesFocusedRef.current = true
            }}
            onMaxLogLinesChange={setMaxLogLinesDraft}
            onMaxLogLinesCommit={commitMaxLogLines}
            onTraceMaxFocus={() => {
              traceMaxFocusedRef.current = true
            }}
            onTraceMaxChange={setTraceMaxDraft}
            onTraceMaxCommit={commitTraceMax}
            onPatch={(patch) => patchMutation.mutate(patch)}
            onAction={(action, extra) => actionMutation.mutate({ action, extra })}
          />
        </Col>
      </Row>
    </div>
  )
}

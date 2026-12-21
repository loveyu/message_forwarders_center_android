import { useEffect, useRef, useState } from "react"
import { Alert, App as AntdApp, Card, Col, Row } from "antd"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { CodeEditor } from "@/components/CodeEditor"
import { DebugApiError } from "@/core/api/client"
import { debugApi } from "@/core/api/endpoints"
import type { ConfigValidationData } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"
import { AppDataBackupCard } from "./config/AppDataBackupCard"
import { ConfigHeaderBar } from "./config/ConfigHeaderBar"
import { ConfigSidebarCards } from "./config/ConfigSidebarCards"
import { ConfigValidationAlert } from "./config/ConfigValidationAlert"

export default function ConfigPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const canQuery = Boolean(token) && !authRequired
  const isMobile = useIsMobile()

  const [yamlText, setYamlText] = useState("")
  const [isDirty, setIsDirty] = useState(false)
  const [persist, setPersist] = useState(true)
  const [downloadUrl, setDownloadUrl] = useState("")
  const [downloadInsecure, setDownloadInsecure] = useState(false)
  const [validation, setValidation] = useState<ConfigValidationData | null>(null)
  const [lastApplyMsg, setLastApplyMsg] = useState<string | null>(null)

  const yamlDirtyRef = useRef(false)
  const yamlTextRef = useRef(yamlText)
  yamlTextRef.current = yamlText
  const urlInitializedRef = useRef(false)

  const markDirty = (dirty: boolean) => {
    yamlDirtyRef.current = dirty
    setIsDirty(dirty)
  }

  const showConfigError = (err: unknown, fallback: string) => {
    if (err instanceof DebugApiError && Array.isArray(err.details?.errors)) {
      const details = err.details as unknown as ConfigValidationData
      setValidation({
        valid: Boolean(details.valid),
        errors: details.errors,
        warnings: Array.isArray(details.warnings) ? details.warnings : [],
        summary: details.summary,
      })
    }
    message.error(err instanceof Error ? err.message : fallback)
  }

  const configQ = useQuery({
    queryKey: ["config"],
    queryFn: ({ signal }) => debugApi.getConfig({ signal }),
    enabled: canQuery,
  })
  const backupsQ = useQuery({
    queryKey: ["backups"],
    queryFn: ({ signal }) => debugApi.getBackups({ signal }),
    enabled: canQuery,
  })

  useEffect(() => {
    if (!configQ.data) return
    if (!yamlDirtyRef.current) {
      setYamlText(configQ.data.yaml)
    }
    if (!urlInitializedRef.current && configQ.data.configUrl) {
      urlInitializedRef.current = true
      setDownloadUrl(configQ.data.configUrl)
    }
  }, [configQ.data, configQ.dataUpdatedAt])

  const validateMutation = useMutation({
    mutationFn: (snapshotYaml: string) => debugApi.validateConfig(snapshotYaml),
    onSuccess: (res, snapshotYaml) => {
      if (yamlTextRef.current !== snapshotYaml) return
      setValidation(res)
      if (res.valid) {
        message.success("YAML 校验通过")
      } else {
        message.warning(`校验发现 ${res.errors.length} 个错误`)
      }
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "校验失败"),
  })

  const applyMutation = useMutation({
    mutationFn: (vars: { yaml: string; persist: boolean; configUrl?: string }) =>
      debugApi.applyConfig(vars),
    onSuccess: (res, vars) => {
      if (vars.persist && yamlTextRef.current === vars.yaml) {
        markDirty(false)
      }
      setValidation(null)
      const summary = `热加载成功 (${res.elapsedMs}ms) · 运行组件 ${res.componentRunning}/${res.componentTotal} · 错误 ${res.componentErrors.length}`
      setLastApplyMsg(summary)
      message.success(summary)
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["components"] })
      if (vars.persist) {
        void queryClient.invalidateQueries({ queryKey: ["config"] })
      }
    },
    onError: (err) => showConfigError(err, "应用失败"),
  })

  const downloadMutation = useMutation({
    mutationFn: () =>
      debugApi.downloadConfig({
        url: downloadUrl.trim() || undefined,
        insecure: downloadInsecure,
        apply: true,
        persist: true,
        backup: true,
      }),
    onSuccess: (res) => {
      markDirty(false)
      setValidation(null)
      message.success(`远程配置拉取并应用成功 (${res.elapsedMs ?? 0}ms)`)
      void configQ.refetch().then((r) => {
        if (r.data && !yamlDirtyRef.current) {
          setYamlText(r.data.yaml)
        }
      })
      void queryClient.invalidateQueries({ queryKey: ["backups"] })
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["components"] })
    },
    onError: (err) => showConfigError(err, "远程下载失败"),
  })

  const restoreMutation = useMutation({
    mutationFn: (fileName: string) =>
      debugApi.restoreBackup({ fileName, apply: true, persist: true }),
    onSuccess: (_, fileName) => {
      markDirty(false)
      setValidation(null)
      message.success(`已恢复备份 ${fileName} 并热加载`)
      void configQ.refetch().then((r) => {
        if (r.data && !yamlDirtyRef.current) {
          setYamlText(r.data.yaml)
        }
      })
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["components"] })
    },
    onError: (err) => showConfigError(err, "恢复备份失败"),
  })

  const isConfigBusy =
    applyMutation.isPending || downloadMutation.isPending || restoreMutation.isPending

  const handleReloadConfig = () => {
    void configQ.refetch().then((r) => {
      if (r.error) {
        message.error(r.error instanceof Error ? r.error.message : "重新读取设备配置失败")
        return
      }
      if (r.data) {
        markDirty(false)
        setValidation(null)
        setYamlText(r.data.yaml)
      }
    })
  }

  return (
    <div className="flex flex-col gap-4">
      <ConfigHeaderBar
        isMobile={isMobile}
        persist={persist}
        isDirty={isDirty}
        isConfigBusy={isConfigBusy}
        reloading={configQ.isFetching}
        validating={validateMutation.isPending}
        applying={applyMutation.isPending}
        onPersistChange={setPersist}
        onReload={handleReloadConfig}
        onValidate={() => validateMutation.mutate(yamlText)}
        onApply={() =>
          applyMutation.mutate({
            yaml: yamlText,
            persist,
            configUrl: downloadUrl.trim() || undefined,
          })
        }
      />

      {lastApplyMsg && (
        <Alert
          type="success"
          showIcon
          closable
          title={lastApplyMsg}
          onClose={() => setLastApplyMsg(null)}
        />
      )}

      {validation && (
        <ConfigValidationAlert validation={validation} onClose={() => setValidation(null)} />
      )}

      <Row gutter={[12, 12]}>
        <Col xs={24} xl={16}>
          <Card size="small" title="YAML 配置内容">
            <CodeEditor
              value={yamlText}
              onChange={(val) => {
                markDirty(true)
                setValidation(null)
                setYamlText(val)
              }}
              language="yaml"
              height={isMobile ? "55vh" : "calc(100vh - 300px)"}
              showToolbar
              placeholder="在此编辑 FlowGate YAML 配置..."
            />
          </Card>
        </Col>

        <Col xs={24} xl={8}>
          <ConfigSidebarCards
            downloadUrl={downloadUrl}
            downloadInsecure={downloadInsecure}
            isConfigBusy={isConfigBusy}
            downloading={downloadMutation.isPending}
            restoringFileName={restoreMutation.isPending ? restoreMutation.variables : undefined}
            backups={backupsQ.data?.items ?? []}
            backupCount={backupsQ.data?.count ?? 0}
            backupsLoading={backupsQ.isLoading}
            onDownloadUrlChange={setDownloadUrl}
            onDownloadInsecureChange={setDownloadInsecure}
            onDownloadApply={() => downloadMutation.mutate()}
            onRefreshBackups={() => void backupsQ.refetch()}
            onRestoreBackup={(fileName) => restoreMutation.mutate(fileName)}
          />
          <AppDataBackupCard />
        </Col>
      </Row>
    </div>
  )
}

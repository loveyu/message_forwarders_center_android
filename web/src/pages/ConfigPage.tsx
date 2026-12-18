import { useEffect, useRef, useState } from "react"
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Checkbox,
  Col,
  Input,
  Popconfirm,
  Row,
  Space,
  Table,
  Typography,
} from "antd"
import {
  CheckCircleOutlined,
  CloudDownloadOutlined,
  HistoryOutlined,
  ReloadOutlined,
  SaveOutlined,
} from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { CodeBlock } from "@/components/CodeBlock"
import { CodeEditor } from "@/components/CodeEditor"
import { debugApi } from "@/core/api/endpoints"
import type { BackupItem, ConfigValidationData } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"

function formatTime(ms: number): string {
  return new Date(ms).toLocaleString()
}

export default function ConfigPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)
  const isMobile = useIsMobile()
  const btnSize = isMobile ? "small" : "middle"

  const [yamlText, setYamlText] = useState("")
  const [persist, setPersist] = useState(true)
  const [downloadUrl, setDownloadUrl] = useState("")
  const [downloadInsecure, setDownloadInsecure] = useState(false)
  const [validation, setValidation] = useState<ConfigValidationData | null>(null)
  const [lastApplyMsg, setLastApplyMsg] = useState<string | null>(null)

  const yamlDirtyRef = useRef(false)
  const urlInitializedRef = useRef(false)

  const configQ = useQuery({
    queryKey: ["config"],
    queryFn: () => debugApi.getConfig(),
    enabled: Boolean(token),
  })
  const backupsQ = useQuery({
    queryKey: ["backups"],
    queryFn: () => debugApi.getBackups(),
    enabled: Boolean(token),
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
  }, [configQ.data])

  const validateMutation = useMutation({
    mutationFn: () => debugApi.validateConfig(yamlText),
    onSuccess: (res) => {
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
    mutationFn: () =>
      debugApi.applyConfig({
        yaml: yamlText,
        persist,
        configUrl: downloadUrl.trim() || undefined,
      }),
    onSuccess: (res) => {
      yamlDirtyRef.current = false
      setValidation(null)
      const summary = `热加载成功 (${res.elapsedMs}ms) · 运行组件 ${res.componentRunning}/${res.componentTotal} · 错误 ${res.componentErrors.length}`
      setLastApplyMsg(summary)
      message.success(summary)
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["components"] })
      void queryClient.invalidateQueries({ queryKey: ["config"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "应用失败"),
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
      yamlDirtyRef.current = false
      message.success(`远程配置拉取并应用成功 (${res.elapsedMs ?? 0}ms)`)
      void queryClient.invalidateQueries({ queryKey: ["config"] })
      void queryClient.invalidateQueries({ queryKey: ["backups"] })
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["components"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "远程下载失败"),
  })

  const restoreMutation = useMutation({
    mutationFn: (fileName: string) =>
      debugApi.restoreBackup({ fileName, apply: true, persist: true }),
    onSuccess: (_, fileName) => {
      yamlDirtyRef.current = false
      message.success(`已恢复备份 ${fileName} 并热加载`)
      void queryClient.invalidateQueries({ queryKey: ["config"] })
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["components"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "恢复备份失败"),
  })

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          配置编辑与备份
        </Typography.Title>
        <Space wrap size={isMobile ? 6 : 8}>
          <Checkbox checked={persist} onChange={(e) => setPersist(e.target.checked)}>
            保存持久化到设备
          </Checkbox>
          <Button
            size={btnSize}
            icon={<ReloadOutlined />}
            loading={configQ.isFetching}
            onClick={() =>
              configQ.refetch().then((r) => {
                if (r.data) {
                  yamlDirtyRef.current = false
                  setYamlText(r.data.yaml)
                }
              })
            }
          >
            重新读取设备配置
          </Button>
          <Button
            size={btnSize}
            icon={<CheckCircleOutlined />}
            loading={validateMutation.isPending}
            onClick={() => validateMutation.mutate()}
          >
            仅校验
          </Button>
          <Popconfirm
            title={
              persist
                ? "确认校验、热加载并持久化覆盖设备配置？"
                : "确认校验并临时热加载配置（不持久化）？"
            }
            onConfirm={() => applyMutation.mutate()}
          >
            <Button
              size={btnSize}
              type="primary"
              icon={<SaveOutlined />}
              loading={applyMutation.isPending}
            >
              校验并热加载
            </Button>
          </Popconfirm>
        </Space>
      </div>

      {lastApplyMsg && (
        <Alert
          type="success"
          showIcon
          closable
          message={lastApplyMsg}
          onClose={() => setLastApplyMsg(null)}
        />
      )}

      {validation && (
        <Alert
          type={validation.valid ? "success" : "error"}
          showIcon
          closable
          onClose={() => setValidation(null)}
          message={
            validation.valid
              ? `配置校验通过${validation.warnings.length ? `（${validation.warnings.length} 条警告）` : ""}`
              : `配置校验失败（${validation.errors.length} 条错误）`
          }
          description={
            <div className="space-y-1 text-xs">
              {validation.errors.map((e, i) => (
                <div key={`e-${i}`} className="text-red-500">
                  [ERROR] {e}
                </div>
              ))}
              {validation.warnings.map((w, i) => (
                <div key={`w-${i}`} className="text-amber-500">
                  [WARN] {w}
                </div>
              ))}
              {validation.summary && (
                <div className="pt-1">
                  <CodeBlock
                    value={validation.summary}
                    language="json"
                    title="校验摘要"
                    compact
                    showLineNumbers={false}
                    maxHeight="180px"
                  />
                </div>
              )}
            </div>
          }
        />
      )}

      <Row gutter={[12, 12]}>
        <Col xs={24} xl={16}>
          <Card size="small" title="YAML 配置内容">
            <CodeEditor
              value={yamlText}
              onChange={(val) => {
                yamlDirtyRef.current = true
                setYamlText(val)
              }}
              language="yaml"
              height={isMobile ? "55vh" : "calc(100vh - 300px)"}
              showToolbar
              placeholder="在此编辑 FlowGate YAML 配置..."
            />
          </Card>
        </Col>

        <Col xs={24} xl={8} className="space-y-4">
          <Card size="small" title="从 URL 拉取配置">
            <div className="space-y-2">
              <Input
                value={downloadUrl}
                onChange={(e) => setDownloadUrl(e.target.value)}
                placeholder="https://example.com/config.yaml"
              />
              <div className="flex flex-wrap items-center justify-between gap-2">
                <Checkbox
                  checked={downloadInsecure}
                  onChange={(e) => setDownloadInsecure(e.target.checked)}
                >
                  忽略 HTTPS 证书
                </Checkbox>
                <Popconfirm
                  title="确认从 URL 下载并热加载覆盖当前设备配置？（将自动备份当前配置）"
                  onConfirm={() => downloadMutation.mutate()}
                >
                  <Button
                    type="primary"
                    size="small"
                    icon={<CloudDownloadOutlined />}
                    loading={downloadMutation.isPending}
                  >
                    下载并应用
                  </Button>
                </Popconfirm>
              </div>
            </div>
          </Card>

          <Card
            size="small"
            title={
              <Space size={6}>
                <HistoryOutlined />
                配置历史备份 ({backupsQ.data?.count ?? 0})
              </Space>
            }
            extra={
              <Button
                size="small"
                type="text"
                icon={<ReloadOutlined />}
                onClick={() => backupsQ.refetch()}
              />
            }
          >
            <Table<BackupItem>
              size="small"
              rowKey="fileName"
              loading={backupsQ.isLoading}
              dataSource={backupsQ.data?.items ?? []}
              pagination={{ pageSize: 8 }}
              scroll={{ x: 280 }}
              locale={{ emptyText: "暂无备份" }}
              columns={[
                {
                  title: "备份文件",
                  dataIndex: "displayName",
                  render: (v: string, r) => (
                    <div className="text-xs">
                      <div className="break-all font-medium">{v}</div>
                      <Typography.Text type="secondary" className="text-[11px]">
                        {formatTime(r.timestampMs)} · {(r.sizeBytes / 1024).toFixed(1)} KB
                      </Typography.Text>
                    </div>
                  ),
                },
                {
                  title: "操作",
                  width: 72,
                  render: (_, r) => (
                    <Popconfirm
                      title={`恢复并热加载 ${r.displayName}？`}
                      onConfirm={() => restoreMutation.mutate(r.fileName)}
                    >
                      <Button size="small" type="link" loading={restoreMutation.isPending}>
                        恢复
                      </Button>
                    </Popconfirm>
                  ),
                },
              ]}
            />
          </Card>
        </Col>
      </Row>
    </div>
  )
}

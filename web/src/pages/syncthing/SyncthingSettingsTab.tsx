import { useEffect, useRef, useState } from "react"
import {
  Alert,
  App,
  Button,
  Card,
  Checkbox,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Space,
  Switch,
  Typography,
} from "antd"
import { syncthingApi } from "@/core/api/syncthingApi"
import type { SyncthingOverviewBundle, SyncthingPluginStatusData } from "@/core/api/syncthingTypes"

interface Props {
  pluginStatus: SyncthingPluginStatusData
  bundle: SyncthingOverviewBundle | null
  onRefresh: () => void
}

interface OptionsFormValues {
  localDeviceName: string
  globalAnnounceEnabled: boolean
  localAnnounceEnabled: boolean
  relaysEnabled: boolean
  natEnabled: boolean
  limitBandwidthInLan: boolean
  maxSendKbps: number
  maxRecvKbps: number
  listenAddressesText: string
  globalAnnounceServersText: string
  reconnectionIntervalS: number
  keepTemporariesH: number
}

export function SyncthingSettingsTab({ pluginStatus, bundle, onRefresh }: Props) {
  const { message } = App.useApp()
  const [form] = Form.useForm<OptionsFormValues>()
  const [savingOpts, setSavingOpts] = useState(false)
  const [maintBusy, setMaintBusy] = useState(false)
  const [modalKind, setModalKind] = useState<"export" | "import" | "install" | null>(null)
  const [modalPath, setModalPath] = useState("")
  const [modalPassword, setModalPassword] = useState("")
  const [includeIndexDb, setIncludeIndexDb] = useState(true)
  const lastSyncedSigRef = useRef<string | null>(null)
  const lastMyIdRef = useRef<string | null>(null)
  const dirtyRef = useRef(false)

  useEffect(() => {
    if (!bundle) {
      dirtyRef.current = false
      lastSyncedSigRef.current = null
      lastMyIdRef.current = null
      return
    }
    if (lastMyIdRef.current !== null && lastMyIdRef.current !== bundle.systemStatus.myID) {
      dirtyRef.current = false
      lastSyncedSigRef.current = null
    }
    lastMyIdRef.current = bundle.systemStatus.myID
    const o = bundle.options
    const nextValues: OptionsFormValues = {
      localDeviceName: bundle.localDeviceName,
      globalAnnounceEnabled: o.globalAnnounceEnabled,
      localAnnounceEnabled: o.localAnnounceEnabled,
      relaysEnabled: o.relaysEnabled,
      natEnabled: o.natEnabled,
      limitBandwidthInLan: o.limitBandwidthInLan,
      maxSendKbps: o.maxSendKbps,
      maxRecvKbps: o.maxRecvKbps,
      listenAddressesText: (o.listenAddresses ?? ["default"]).join(", "),
      globalAnnounceServersText: (o.globalAnnounceServers ?? ["default"]).join(", "),
      reconnectionIntervalS: o.reconnectionIntervalS,
      keepTemporariesH: o.keepTemporariesH,
    }
    const sig = JSON.stringify(nextValues)
    if (lastSyncedSigRef.current !== null && (lastSyncedSigRef.current === sig || dirtyRef.current)) {
      return
    }
    lastSyncedSigRef.current = sig
    form.setFieldsValue(nextValues)
  }, [bundle, form])

  const handleSaveOptions = async () => {
    if (!bundle) return
    let values: OptionsFormValues
    try {
      values = await form.validateFields()
    } catch {
      return
    }
    setSavingOpts(true)
    try {
      const parseList = (raw: string) => {
        const arr = raw
          .split(/[,\n]/)
          .map((s) => s.trim())
          .filter(Boolean)
        return arr.length > 0 ? arr : ["default"]
      }
      await syncthingApi.saveOptions(
        {
          globalAnnounceEnabled: values.globalAnnounceEnabled,
          localAnnounceEnabled: values.localAnnounceEnabled,
          relaysEnabled: values.relaysEnabled,
          natEnabled: values.natEnabled,
          limitBandwidthInLan: values.limitBandwidthInLan,
          maxSendKbps: values.maxSendKbps ?? 0,
          maxRecvKbps: values.maxRecvKbps ?? 0,
          listenAddresses: parseList(values.listenAddressesText),
          globalAnnounceServers: parseList(values.globalAnnounceServersText),
          reconnectionIntervalS: values.reconnectionIntervalS ?? 60,
          keepTemporariesH: values.keepTemporariesH ?? 24,
        },
        values.localDeviceName,
        bundle.systemStatus.myID,
      )
      dirtyRef.current = false
      lastSyncedSigRef.current = null
      message.success("Syncthing 核心选项已保存")
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "保存失败")
    } finally {
      setSavingOpts(false)
    }
  }

  const runMaint = async (label: string, fn: () => Promise<unknown>): Promise<boolean> => {
    setMaintBusy(true)
    try {
      await fn()
      message.success(`${label}成功`)
      onRefresh()
      return true
    } catch (err) {
      message.error(err instanceof Error ? err.message : `${label}失败`)
      return false
    } finally {
      setMaintBusy(false)
    }
  }

  const handleModalSubmit = async () => {
    const kind = modalKind
    if (!kind || maintBusy) return
    let ok = false
    if (kind === "export") {
      ok = await runMaint("导出备份", () =>
        syncthingApi.exportBackup({
          outputPath: modalPath.trim() || undefined,
          password: modalPassword || undefined,
          includeIndexDb,
        }),
      )
    } else if (kind === "import") {
      ok = await runMaint("导入备份", () =>
        syncthingApi.importBackup({
          sourcePath: modalPath.trim() || undefined,
          password: modalPassword || undefined,
        }),
      )
      if (ok) {
        dirtyRef.current = false
        lastSyncedSigRef.current = null
      }
    } else if (kind === "install") {
      ok = await runMaint("安装插件", () =>
        syncthingApi.runPluginAction("install", { source: modalPath.trim() }, 120_000),
      )
    }
    if (ok) {
      setModalKind(null)
    }
  }

  return (
    <div className="flex flex-col gap-4">
      {bundle && (
        <Card
          size="small"
          title="Syncthing 核心选项"
          extra={
            <Button type="primary" size="small" loading={savingOpts} onClick={handleSaveOptions}>
              保存选项
            </Button>
          }
        >
          <Form
            form={form}
            layout="vertical"
            size="middle"
            onValuesChange={() => {
              dirtyRef.current = true
            }}
          >
            <div className="grid grid-cols-1 gap-x-4 md:grid-cols-2">
              <Form.Item name="localDeviceName" label="本机设备名称">
                <Input />
              </Form.Item>
              <Form.Item name="listenAddressesText" label="协议监听地址（逗号分隔）">
                <Input />
              </Form.Item>
              <Form.Item name="globalAnnounceServersText" label="全球发现服务器（逗号分隔）">
                <Input />
              </Form.Item>
              <div className="grid grid-cols-2 gap-3">
                <Form.Item name="maxSendKbps" label="上传限速 (KB/s)">
                  <InputNumber min={0} className="!w-full" />
                </Form.Item>
                <Form.Item name="maxRecvKbps" label="下载限速 (KB/s)">
                  <InputNumber min={0} className="!w-full" />
                </Form.Item>
              </div>
              <div className="grid grid-cols-2 gap-3">
                <Form.Item name="reconnectionIntervalS" label="重连间隔 (秒)">
                  <InputNumber min={5} className="!w-full" />
                </Form.Item>
                <Form.Item name="keepTemporariesH" label="保留临时文件 (小时)">
                  <InputNumber min={0} className="!w-full" />
                </Form.Item>
              </div>
            </div>
            <div className="grid grid-cols-2 gap-3 md:grid-cols-5">
              <Form.Item name="globalAnnounceEnabled" label="全球发现" valuePropName="checked">
                <Switch />
              </Form.Item>
              <Form.Item name="localAnnounceEnabled" label="本地发现" valuePropName="checked">
                <Switch />
              </Form.Item>
              <Form.Item name="relaysEnabled" label="启用中继" valuePropName="checked">
                <Switch />
              </Form.Item>
              <Form.Item name="natEnabled" label="NAT 穿透" valuePropName="checked">
                <Switch />
              </Form.Item>
              <Form.Item name="limitBandwidthInLan" label="局域网限速" valuePropName="checked">
                <Switch />
              </Form.Item>
            </div>
          </Form>
        </Card>
      )}

      <Card size="small" title="插件与数据迁移维护">
        <div className="flex flex-col gap-3">
          {pluginStatus.running && (
            <Typography.Text type="secondary" className="text-xs">
              导入备份、导出备份与重置索引库需先停止 Syncthing 服务。
            </Typography.Text>
          )}
          <Space wrap>
            <Button
              loading={maintBusy}
              onClick={() => {
                setModalPath("")
                setModalKind("install")
              }}
            >
              {pluginStatus.installed ? "更新插件 (.so)" : "安装插件 (.so)"}
            </Button>
            {pluginStatus.hasBackupSo && (
              <Popconfirm
                title="确认回滚到上一版本插件？"
                onConfirm={() => runMaint("回滚插件", () => syncthingApi.runPluginAction("rollback"))}
              >
                <Button loading={maintBusy}>回滚插件</Button>
              </Popconfirm>
            )}
            <Button
              disabled={pluginStatus.running}
              loading={maintBusy}
              onClick={() => {
                setModalPath("")
                setModalPassword("")
                setIncludeIndexDb(true)
                setModalKind("export")
              }}
            >
              导出备份 ZIP
            </Button>
            <Button
              disabled={pluginStatus.running}
              loading={maintBusy}
              onClick={() => {
                setModalPath("sdcard://backups/syncthing/config.zip")
                setModalPassword("")
                setModalKind("import")
              }}
            >
              导入备份 ZIP
            </Button>
            <Popconfirm
              title="确认重置索引数据库？"
              description="仅删除 index-v2 索引库并在下次启动重扫，不会删除用户文件。"
              onConfirm={() => runMaint("重置索引库", () => syncthingApi.runPluginAction("reset_index"))}
            >
              <Button danger disabled={pluginStatus.running} loading={maintBusy}>
                重置索引库
              </Button>
            </Popconfirm>
          </Space>
        </div>
      </Card>

      <Modal
        open={modalKind !== null}
        onCancel={() => {
          if (!maintBusy) setModalKind(null)
        }}
        closable={!maintBusy}
        keyboard={!maintBusy}
        mask={{ closable: !maintBusy }}
        confirmLoading={maintBusy}
        onOk={handleModalSubmit}
        okText={modalKind === "import" ? "确认覆盖导入" : "确认执行"}
        okButtonProps={{ danger: modalKind === "import" }}
        title={
          modalKind === "export"
            ? "导出 Syncthing 备份"
            : modalKind === "import"
              ? "导入 Syncthing 备份"
              : "安装 / 更新 Syncthing 插件"
        }
      >
        <div className="flex flex-col gap-3">
          {modalKind === "import" && (
            <Alert
              type="warning"
              showIcon
              title="将覆盖手机当前 Syncthing 配置、设备密钥与索引数据，操作不可撤销。"
            />
          )}
          <Input
            value={modalPath}
            onChange={(e) => setModalPath(e.target.value)}
            placeholder={
              modalKind === "install"
                ? "https://... 或 sdcard://libsyncthing_plugin.so.gz"
                : modalKind === "export"
                  ? "留空使用默认 sdcard://backups/syncthing/..."
                  : "sdcard://backups/syncthing/config.zip"
            }
          />
          {modalKind !== "install" && (
            <Input.Password
              value={modalPassword}
              onChange={(e) => setModalPassword(e.target.value)}
              placeholder="ZIP 密码（未加密留空）"
            />
          )}
          {modalKind === "export" && (
            <Checkbox checked={includeIndexDb} onChange={(e) => setIncludeIndexDb(e.target.checked)}>
              包含索引数据库（index-v2）
            </Checkbox>
          )}
        </div>
      </Modal>
    </div>
  )
}

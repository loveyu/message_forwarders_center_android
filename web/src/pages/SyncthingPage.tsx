import { useCallback, useEffect, useRef, useState } from "react"
import {
  Alert,
  App,
  Button,
  Card,
  Dropdown,
  Modal,
  Popconfirm,
  QRCode,
  Segmented,
  Space,
  Spin,
  Switch,
  Tabs,
  Tag,
  Typography,
} from "antd"
import type { MenuProps } from "antd"
import {
  DownOutlined,
  ExportOutlined,
  PauseCircleOutlined,
  PlayCircleOutlined,
  QrcodeOutlined,
  ReloadOutlined,
  SyncOutlined,
} from "@ant-design/icons"
import { syncthingApi } from "@/core/api/syncthingApi"
import { useAppStore } from "@/core/store/app"
import type {
  SyncthingControlMode,
  SyncthingDiskChangeEvent,
  SyncthingOverviewBundle,
  SyncthingPluginStatusData,
} from "@/core/api/syncthingTypes"
import { CopyableText } from "@/components/CopyableText"
import { formatBytes, formatRate, formatShortIso, formatUptime } from "./syncthing/format"
import { SyncthingChangesTab } from "./syncthing/SyncthingChangesTab"
import { SyncthingDevicesTab } from "./syncthing/SyncthingDevicesTab"
import { SyncthingFoldersTab } from "./syncthing/SyncthingFoldersTab"
import { SyncthingSettingsTab } from "./syncthing/SyncthingSettingsTab"

export default function SyncthingPage() {
  const { message, modal } = App.useApp()
  const authRequired = useAppStore((s) => s.authRequired)
  const [activeTab, setActiveTab] = useState("folders")
  const [pluginStatus, setPluginStatus] = useState<SyncthingPluginStatusData | null>(null)
  const [bundle, setBundle] = useState<SyncthingOverviewBundle | null>(null)
  const [changes, setChanges] = useState<SyncthingDiskChangeEvent[]>([])
  const [loading, setLoading] = useState(true)
  const [changesLoading, setChangesLoading] = useState(false)
  const [actionBusy, setActionBusy] = useState(false)
  const [qrOpen, setQrOpen] = useState(false)
  const [totalRates, setTotalRates] = useState({ inBps: 0, outBps: 0 })
  const [deviceRates, setDeviceRates] = useState<Record<string, { inBps: number; outBps: number }>>({})
  const overviewAbortRef = useRef<AbortController | null>(null)
  const overviewInFlightRef = useRef(false)
  const changesAbortRef = useRef<AbortController | null>(null)
  const prevTrafficRef = useRef<{
    atMs: number
    totalIn: number
    totalOut: number
    devices: Record<string, { inB: number; outB: number }>
  } | null>(null)

  const isAbortError = (err: unknown): boolean => err instanceof DOMException && err.name === "AbortError"

  const loadData = useCallback(async (showSpin = false, force = false) => {
    if (authRequired) return
    if (!showSpin && !force && overviewInFlightRef.current) return
    overviewAbortRef.current?.abort()
    const ctrl = new AbortController()
    overviewAbortRef.current = ctrl
    overviewInFlightRef.current = true
    if (showSpin) setLoading(true)
    try {
      const st = await syncthingApi.getPluginStatus(false, ctrl.signal)
      if (overviewAbortRef.current !== ctrl) return
      setPluginStatus(st)
      if (!st.running) {
        setBundle(null)
        setTotalRates({ inBps: 0, outBps: 0 })
        setDeviceRates({})
        prevTrafficRef.current = null
        return
      }
      const next = await syncthingApi.fetchOverview(ctrl.signal)
      if (overviewAbortRef.current !== ctrl) return
      const prev = prevTrafficRef.current
      const nowMs = next.fetchedAtMonoMs
      const totalIn = next.connections.total?.inBytesTotal ?? 0
      const totalOut = next.connections.total?.outBytesTotal ?? 0
      const devMap: Record<string, { inB: number; outB: number }> = {}
      const nextDevRates: Record<string, { inBps: number; outBps: number }> = {}
      for (const [id, conn] of Object.entries(next.connections.connections ?? {})) {
        devMap[id] = { inB: conn.inBytesTotal, outB: conn.outBytesTotal }
        if (prev && nowMs - prev.atMs > 200 && prev.devices[id]) {
          const dt = nowMs - prev.atMs
          nextDevRates[id] = {
            inBps: conn.inBytesTotal >= prev.devices[id].inB ? Math.round(((conn.inBytesTotal - prev.devices[id].inB) * 1000) / dt) : 0,
            outBps: conn.outBytesTotal >= prev.devices[id].outB ? Math.round(((conn.outBytesTotal - prev.devices[id].outB) * 1000) / dt) : 0,
          }
        }
      }
      if (prev && nowMs - prev.atMs > 200) {
        const dt = nowMs - prev.atMs
        setTotalRates({
          inBps: totalIn >= prev.totalIn ? Math.round(((totalIn - prev.totalIn) * 1000) / dt) : 0,
          outBps: totalOut >= prev.totalOut ? Math.round(((totalOut - prev.totalOut) * 1000) / dt) : 0,
        })
      }
      prevTrafficRef.current = { atMs: nowMs, totalIn, totalOut, devices: devMap }
      setDeviceRates(nextDevRates)
      setBundle(next)
    } catch (err) {
      if (!isAbortError(err) && showSpin && overviewAbortRef.current === ctrl) {
        message.error(err instanceof Error ? err.message : "加载 Syncthing 状态失败")
      }
    } finally {
      if (overviewAbortRef.current === ctrl) {
        overviewInFlightRef.current = false
        if (showSpin) setLoading(false)
      }
    }
  }, [authRequired, message])

  const loadChanges = useCallback(async () => {
    if (authRequired) return
    changesAbortRef.current?.abort()
    const ctrl = new AbortController()
    changesAbortRef.current = ctrl
    setChangesLoading(true)
    try {
      const list = await syncthingApi.fetchRecentChanges(100, ctrl.signal)
      if (changesAbortRef.current === ctrl) setChanges(list)
    } catch (err) {
      if (!isAbortError(err) && changesAbortRef.current === ctrl) {
        message.error(err instanceof Error ? err.message : "加载最近变更失败")
      }
    } finally {
      if (changesAbortRef.current === ctrl) setChangesLoading(false)
    }
  }, [authRequired, message])

  useEffect(() => {
    if (authRequired) return
    void loadData(true)
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") {
        void loadData(false)
      }
    }, 5_000)
    const onVisible = () => {
      if (document.visibilityState === "visible") {
        void loadData(false)
      }
    }
    document.addEventListener("visibilitychange", onVisible)
    return () => {
      window.clearInterval(timer)
      document.removeEventListener("visibilitychange", onVisible)
      overviewAbortRef.current?.abort()
      overviewAbortRef.current = null
      overviewInFlightRef.current = false
    }
  }, [authRequired, loadData])

  useEffect(() => {
    if (activeTab === "changes" && pluginStatus?.running && !authRequired) {
      void loadChanges()
    }
    return () => {
      changesAbortRef.current?.abort()
    }
  }, [activeTab, pluginStatus?.running, authRequired, loadChanges])

  const runAction = async (label: string, fn: () => Promise<unknown>) => {
    setActionBusy(true)
    try {
      await fn()
      message.success(`${label}成功`)
      await loadData(false, true)
    } catch (err) {
      message.error(err instanceof Error ? err.message : `${label}失败`)
    } finally {
      setActionBusy(false)
    }
  }

  const openNativeWebGui = async () => {
    try {
      const ticket = await syncthingApi.issueUiTicket()
      window.open(ticket.url, "_blank", "noopener,noreferrer")
    } catch (err) {
      message.error(err instanceof Error ? err.message : "获取 Web GUI 入口失败")
    }
  }

  if (loading && !pluginStatus) {
    return (
      <div className="flex h-64 items-center justify-center">
        <Spin size="large" />
      </div>
    )
  }

  const deviceId = bundle?.systemStatus.myID || pluginStatus?.deviceId || ""
  const pendingFolders = bundle?.pendingFolders.length ?? 0
  const pendingDevices = bundle?.pendingDevices.length ?? 0
  const moreMenuItems: MenuProps["items"] = [
    {
      key: "rescan",
      icon: <SyncOutlined />,
      label: "全部重新扫描",
      onClick: () => void runAction("全部重扫", () => syncthingApi.scanFolder()),
    },
    {
      key: "pause-all",
      icon: <PauseCircleOutlined />,
      label: "全部暂停",
      onClick: () => void runAction("全部暂停", () => syncthingApi.setAllPaused(true)),
    },
    {
      key: "resume-all",
      icon: <PlayCircleOutlined />,
      label: "全部恢复",
      onClick: () => void runAction("全部恢复", () => syncthingApi.setAllPaused(false)),
    },
    { type: "divider" },
    {
      key: "qr",
      icon: <QrcodeOutlined />,
      label: "本机二维码",
      onClick: () => setQrOpen(true),
    },
    {
      key: "webgui",
      icon: <ExportOutlined />,
      label: "打开原生 Web GUI",
      onClick: () => void openNativeWebGui(),
    },
  ]

  return (
    <div className="flex flex-col gap-4">
      <Card
        size="small"
        title={
          <Space>
            <SyncOutlined />
            <span>Syncthing 文件同步管理</span>
            {pluginStatus && (
              <Tag color={pluginStatus.running ? "success" : "default"} className="!m-0">
                {pluginStatus.running ? "运行中" : pluginStatus.installed ? "已停止" : "未安装插件"}
              </Tag>
            )}
            {pluginStatus?.version && <Tag className="!m-0">{pluginStatus.version}</Tag>}
          </Space>
        }
        extra={
          <Space size={6}>
            <Button size="small" icon={<ReloadOutlined />} onClick={() => void loadData(true)}>
              刷新
            </Button>
            {pluginStatus?.running && (
              <Dropdown menu={{ items: moreMenuItems }} trigger={["click"]}>
                <Button size="small" loading={actionBusy}>
                  更多操作 <DownOutlined />
                </Button>
              </Dropdown>
            )}
          </Space>
        }
      >
        {pluginStatus && (
          <div className="flex flex-col gap-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <Space size={6} wrap>
                {!pluginStatus.running ? (
                  <Button
                    type="primary"
                    size="small"
                    disabled={!pluginStatus.installed}
                    loading={actionBusy}
                    onClick={() => void runAction("启动 Syncthing", () => syncthingApi.runPluginAction("start"))}
                  >
                    启动服务
                  </Button>
                ) : (
                  <>
                    <Popconfirm
                      title="确认停止 Syncthing 服务？"
                      description="正在进行的目录同步与设备连接将被中断。"
                      okText="确认停止"
                      okButtonProps={{ danger: true }}
                      onConfirm={() => void runAction("停止 Syncthing", () => syncthingApi.runPluginAction("stop"))}
                    >
                      <Button size="small" danger loading={actionBusy}>
                        停止
                      </Button>
                    </Popconfirm>
                    <Popconfirm
                      title="确认重启 Syncthing 服务？"
                      description="将短暂中断当前同步连接并重新拉起服务。"
                      okText="确认重启"
                      onConfirm={() => void runAction("重启 Syncthing", () => syncthingApi.runPluginAction("restart"))}
                    >
                      <Button size="small" loading={actionBusy}>
                        重启
                      </Button>
                    </Popconfirm>
                  </>
                )}
              </Space>
              <Space wrap>
                <Segmented<SyncthingControlMode>
                  size="small"
                  value={pluginStatus.controlMode}
                  disabled={actionBusy}
                  onChange={(mode) => {
                    if (pluginStatus.running && mode === "force_stop") {
                      modal.confirm({
                        title: "确认切换为手动停止？",
                        content: "将立即停止当前运行中的 Syncthing 服务，直到再次切换运行模式。",
                        okText: "确认停止",
                        okButtonProps: { danger: true },
                        onOk: () => runAction("切换运行模式", () => syncthingApi.setControlMode(mode)),
                      })
                      return
                    }
                    void runAction("切换运行模式", () => syncthingApi.setControlMode(mode))
                  }}
                  options={[
                    { value: "auto", label: "跟随配置" },
                    { value: "force_start", label: "手动常开" },
                    { value: "force_stop", label: "手动停止" },
                  ]}
                />
                <Space size={6}>
                  <Typography.Text type="secondary" className="text-xs">
                    代理
                  </Typography.Text>
                  <Switch
                    size="small"
                    checked={pluginStatus.proxyEnabled}
                    disabled={actionBusy || (!pluginStatus.configuredProxy && !pluginStatus.proxyEnabled)}
                    onChange={(checked) => void runAction(checked ? "开启代理" : "关闭代理", () => syncthingApi.setProxyEnabled(checked))}
                  />
                </Space>
              </Space>
            </div>

            <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-xs">
              {deviceId && (
                <span>
                  <span className="opacity-60">本机 ID：</span>
                  <CopyableText text={deviceId} label="本机 Device ID" className="mono text-xs" />
                </span>
              )}
              {bundle && (
                <>
                  <span>
                    <span className="opacity-60">运行时长：</span>
                    {formatUptime(bundle.systemStatus.uptime)}
                  </span>
                  <span>
                    <span className="opacity-60">↓ </span>
                    {formatRate(totalRates.inBps)} ({formatBytes(bundle.connections.total?.inBytesTotal ?? 0)})
                  </span>
                  <span>
                    <span className="opacity-60">↑ </span>
                    {formatRate(totalRates.outBps)} ({formatBytes(bundle.connections.total?.outBytesTotal ?? 0)})
                  </span>
                  <span>
                    <span className="opacity-60">内存：</span>
                    {formatBytes(bundle.systemStatus.alloc)}
                  </span>
                </>
              )}
              <span>
                <span className="opacity-60">网络出口：</span>
                {pluginStatus.effectiveProxy || "直连"}
              </span>
            </div>

            {pluginStatus.error && <Alert type="error" showIcon title={pluginStatus.error} />}
            {bundle && bundle.systemErrors.length > 0 && (
              <Alert
                type="warning"
                showIcon
                title={`Syncthing 系统通知 (${bundle.systemErrors.length})`}
                description={
                  <div className="flex flex-col gap-0.5 text-xs">
                    {bundle.systemErrors.slice(0, 5).map((e, i) => (
                      <div key={i}>
                        {formatShortIso(e.when)} · {e.message}
                      </div>
                    ))}
                  </div>
                }
                action={
                  <Button size="small" onClick={() => void runAction("清除通知", () => syncthingApi.clearSystemErrors())}>
                    全部清除
                  </Button>
                }
              />
            )}
          </div>
        )}
      </Card>

      {pluginStatus && (
        <Card size="small">
          <Tabs
            activeKey={activeTab}
            onChange={setActiveTab}
            items={[
              {
                key: "folders",
                label: pendingFolders > 0 ? `同步目录 (${pendingFolders})` : "同步目录",
                children: bundle ? (
                  <SyncthingFoldersTab bundle={bundle} onRefresh={() => void loadData(false, true)} />
                ) : (
                  <Typography.Text type="secondary">请先启动 Syncthing 服务以管理同步目录。</Typography.Text>
                ),
              },
              {
                key: "devices",
                label: pendingDevices > 0 ? `远端设备 (${pendingDevices})` : "远端设备",
                children: bundle ? (
                  <SyncthingDevicesTab
                    bundle={bundle}
                    deviceRates={deviceRates}
                    onRefresh={() => void loadData(false, true)}
                  />
                ) : (
                  <Typography.Text type="secondary">请先启动 Syncthing 服务以管理远端设备。</Typography.Text>
                ),
              },
              {
                key: "changes",
                label: "最近变更",
                children: bundle ? (
                  <SyncthingChangesTab
                    changes={changes}
                    folders={bundle.folders}
                    loading={changesLoading}
                    onRefresh={() => void loadChanges()}
                  />
                ) : (
                  <Typography.Text type="secondary">请先启动 Syncthing 服务以查看最近变更。</Typography.Text>
                ),
              },
              {
                key: "settings",
                label: "核心设置与维护",
                children: (
                  <SyncthingSettingsTab
                    pluginStatus={pluginStatus}
                    bundle={bundle}
                    onRefresh={() => void loadData(false, true)}
                  />
                ),
              },
            ]}
          />
        </Card>
      )}

      <Modal
        open={qrOpen}
        onCancel={() => setQrOpen(false)}
        footer={null}
        title={`本机 Device ID 二维码${bundle?.localDeviceName ? ` · ${bundle.localDeviceName}` : ""}`}
      >
        <div className="flex flex-col items-center gap-3 py-2">
          <div className="rounded-lg bg-white p-3">
            <QRCode value={deviceId || "-"} size={220} bordered={false} />
          </div>
          <CopyableText text={deviceId} label="本机 Device ID" className="mono break-all text-center text-xs" />
        </div>
      </Modal>
    </div>
  )
}

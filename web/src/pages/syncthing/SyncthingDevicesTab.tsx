import { useState } from "react"
import { Alert, App, Button, Card, Empty, Progress, Space, Table, Tag, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { PlusOutlined } from "@ant-design/icons"
import { syncthingApi } from "@/core/api/syncthingApi"
import type {
  SyncthingDeviceConfig,
  SyncthingOverviewBundle,
  SyncthingPendingDevice,
} from "@/core/api/syncthingTypes"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { CopyableText } from "@/components/CopyableText"
import { formatBytes, formatRate, formatShortIso } from "./format"
import { SyncthingDeviceDrawer } from "./SyncthingDeviceDrawer"

interface Props {
  bundle: SyncthingOverviewBundle
  deviceRates: Record<string, { inBps: number; outBps: number }>
  onRefresh: () => void
}

export function SyncthingDevicesTab({ bundle, deviceRates, onRefresh }: Props) {
  const { message } = App.useApp()
  const isMobile = useIsMobile()
  const [busyId, setBusyId] = useState<string | null>(null)
  const [drawerState, setDrawerState] = useState<{
    open: boolean
    isNew: boolean
    device: SyncthingDeviceConfig | null
    sharedFolderIds: string[]
  }>({ open: false, isNew: false, device: null, sharedFolderIds: [] })

  const myId = bundle.systemStatus.myID
  const remoteDevices = bundle.devices
    .filter((d) => d.deviceID !== myId)
    .sort((a, b) => {
      const ca = bundle.connections.connections?.[a.deviceID]?.connected ? 1 : 0
      const cb = bundle.connections.connections?.[b.deviceID]?.connected ? 1 : 0
      if (ca !== cb) return cb - ca
      return (a.name || a.deviceID).localeCompare(b.name || b.deviceID)
    })

  const getSharedFolderIds = (deviceId: string) =>
    bundle.folders.filter((f) => f.devices.some((d) => d.deviceID === deviceId)).map((f) => f.id)

  const folderNameMap = new Map(bundle.folders.map((f) => [f.id, f.label || f.id]))

  const openNewDevice = (pending?: SyncthingPendingDevice) => {
    setDrawerState({
      open: true,
      isNew: true,
      device: {
        deviceID: pending?.deviceID ?? "",
        name: pending?.name ?? "",
        addresses: ["dynamic"],
        compression: "metadata",
        introducer: false,
        skipIntroductionRemovals: false,
        autoAcceptFolders: false,
        paused: false,
        untrusted: false,
        maxSendKbps: 0,
        maxRecvKbps: 0,
      },
      sharedFolderIds: [],
    })
  }

  const runDevOp = async (id: string, label: string, fn: () => Promise<unknown>) => {
    setBusyId(id)
    try {
      await fn()
      message.success(`${label}成功`)
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : `${label}失败`)
    } finally {
      setBusyId(null)
    }
  }

  const columns: ColumnsType<SyncthingDeviceConfig> = [
    {
      title: "设备",
      key: "name",
      width: 250,
      render: (_, d) => (
        <div className="flex min-w-0 flex-col gap-0.5">
          <div className="flex flex-wrap items-center gap-1.5">
            <Typography.Text strong>{d.name || d.deviceID.slice(0, 7)}</Typography.Text>
            {d.introducer && <Tag className="!m-0 !text-[11px]">介绍人</Tag>}
            {d.untrusted && <Tag color="purple" className="!m-0 !text-[11px]">加密</Tag>}
          </div>
          <CopyableText text={d.deviceID} label="Device ID" className="mono truncate text-xs opacity-65" />
        </div>
      ),
    },
    {
      title: "连接状态",
      key: "status",
      width: 190,
      render: (_, d) => {
        const conn = bundle.connections.connections?.[d.deviceID]
        const comp = bundle.deviceCompletions[d.deviceID]
        const pct = Math.min(100, Math.floor(comp?.completion ?? 100))
        const paused = d.paused || Boolean(conn?.paused)
        const tag = paused ? (
          <Tag className="!m-0">已暂停</Tag>
        ) : conn?.connected ? (
          <Tag color={pct < 100 ? "processing" : "success"} className="!m-0">
            {pct < 100 ? `同步中 ${pct}%` : "已连接"}
          </Tag>
        ) : (
          <Tag color="default" className="!m-0">未连接</Tag>
        )
        return (
          <div className="flex flex-col gap-1 text-xs">
            <div className="flex items-center gap-1">
              {tag}
              {conn?.connected && conn.type && (
                <Tag className="!m-0 !text-[11px]">{conn.isLocal ? `LAN · ${conn.type}` : conn.type}</Tag>
              )}
            </div>
            {conn?.connected && pct < 100 && <Progress percent={pct} size="small" showInfo={false} />}
            {conn?.connected && conn.address ? (
              <div className="mono truncate opacity-65">{conn.address}</div>
            ) : (
              <div className="opacity-60">上次在线: {formatShortIso(bundle.deviceStats[d.deviceID]?.lastSeen)}</div>
            )}
          </div>
        )
      },
    },
    {
      title: "实时速率 / 流量",
      key: "traffic",
      width: 190,
      render: (_, d) => {
        const conn = bundle.connections.connections?.[d.deviceID]
        const rate = deviceRates[d.deviceID]
        if (!conn?.connected) return <Typography.Text type="secondary">-</Typography.Text>
        return (
          <div className="flex flex-col gap-0.5 text-xs">
            <div>↓ {formatRate(rate?.inBps ?? 0)} ({formatBytes(conn.inBytesTotal)})</div>
            <div>↑ {formatRate(rate?.outBps ?? 0)} ({formatBytes(conn.outBytesTotal)})</div>
          </div>
        )
      },
    },
    {
      title: "共享目录",
      key: "folders",
      width: 200,
      render: (_, d) => {
        const ids = getSharedFolderIds(d.deviceID)
        if (ids.length === 0) return <Typography.Text type="secondary">无</Typography.Text>
        return (
          <div className="flex flex-wrap gap-1">
            {ids.map((fid) => (
              <Tag key={fid} className="!m-0 !text-[11px]">
                {folderNameMap.get(fid) ?? fid}
              </Tag>
            ))}
          </div>
        )
      },
    },
    {
      title: "操作",
      key: "actions",
      width: 120,
      render: (_, d) => (
        <Space size={8}>
          <Button
            size="small"
            type="link"
            className="!h-auto !px-0"
            onClick={() =>
              setDrawerState({
                open: true,
                isNew: false,
                device: d,
                sharedFolderIds: getSharedFolderIds(d.deviceID),
              })
            }
          >
            编辑
          </Button>
          <Button
            size="small"
            type="link"
            loading={busyId === d.deviceID}
            className="!h-auto !px-0"
            onClick={() =>
              runDevOp(d.deviceID, d.paused ? "恢复设备" : "暂停设备", () =>
                syncthingApi.setDevicePaused(d.deviceID, !d.paused),
              )
            }
          >
            {d.paused ? "恢复" : "暂停"}
          </Button>
        </Space>
      ),
    },
  ]

  return (
    <div className="flex flex-col gap-3">
      {bundle.pendingDevices.map((p) => (
        <Alert
          key={p.deviceID}
          type="warning"
          showIcon
          title={`新设备请求连接：${p.name || p.deviceID.slice(0, 7)}`}
          description={`${p.deviceID} · 地址: ${p.address || "-"}`}
          action={
            <Space>
              <Button size="small" type="primary" onClick={() => openNewDevice(p)}>
                添加设备
              </Button>
              <Button
                size="small"
                onClick={() =>
                  runDevOp(p.deviceID, "忽略设备", () => syncthingApi.dismissPendingDevice(p.deviceID))
                }
              >
                忽略
              </Button>
            </Space>
          }
        />
      ))}

      <div className="flex items-center justify-between">
        <Typography.Text type="secondary" className="text-xs">
          共 {remoteDevices.length} 台远端设备
        </Typography.Text>
        <Button type="primary" size="small" icon={<PlusOutlined />} onClick={() => openNewDevice()}>
          添加设备
        </Button>
      </div>

      {isMobile ? (
        remoteDevices.length === 0 ? (
          <Empty description="暂无远端设备" />
        ) : (
          <div className="flex flex-col gap-2.5">
            {remoteDevices.map((d) => {
              const conn = bundle.connections.connections?.[d.deviceID]
              return (
                <Card key={d.deviceID} size="small">
                  <div className="flex flex-col gap-2 text-xs">
                    <div className="flex items-center justify-between">
                      <Typography.Text strong>{d.name || d.deviceID.slice(0, 7)}</Typography.Text>
                      <Tag color={d.paused ? "default" : conn?.connected ? "success" : "default"} className="!m-0">
                        {d.paused ? "已暂停" : conn?.connected ? "已连接" : "未连接"}
                      </Tag>
                    </div>
                    <div className="mono break-all opacity-65">{d.deviceID}</div>
                    <Space size={8}>
                      <Button
                        size="small"
                        type="link"
                        className="!h-auto !px-0"
                        onClick={() =>
                          setDrawerState({
                            open: true,
                            isNew: false,
                            device: d,
                            sharedFolderIds: getSharedFolderIds(d.deviceID),
                          })
                        }
                      >
                        编辑
                      </Button>
                      <Button
                        size="small"
                        type="link"
                        className="!h-auto !px-0"
                        onClick={() =>
                          runDevOp(d.deviceID, d.paused ? "恢复" : "暂停", () =>
                            syncthingApi.setDevicePaused(d.deviceID, !d.paused),
                          )
                        }
                      >
                        {d.paused ? "恢复" : "暂停"}
                      </Button>
                    </Space>
                  </div>
                </Card>
              )
            })}
          </div>
        )
      ) : (
        <Table
          size="small"
          rowKey="deviceID"
          dataSource={remoteDevices}
          columns={columns}
          pagination={false}
          scroll={{ x: 900 }}
          locale={{ emptyText: "暂无远端设备" }}
        />
      )}

      <SyncthingDeviceDrawer
        open={drawerState.open}
        isNew={drawerState.isNew}
        initial={drawerState.device}
        initialSharedFolderIds={drawerState.sharedFolderIds}
        folders={bundle.folders}
        onClose={() => setDrawerState((s) => ({ ...s, open: false }))}
        onSaved={onRefresh}
      />
    </div>
  )
}

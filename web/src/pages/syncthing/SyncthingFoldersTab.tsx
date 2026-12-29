import { useState } from "react"
import {
  Alert,
  App,
  Button,
  Card,
  Dropdown,
  Empty,
  Modal,
  Popconfirm,
  Progress,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
} from "antd"
import type { MenuProps } from "antd"
import type { ColumnsType } from "antd/es/table"
import {
  DownOutlined,
  PlusOutlined,
  RollbackOutlined,
} from "@ant-design/icons"
import { syncthingApi } from "@/core/api/syncthingApi"
import type {
  SyncthingFolderConfig,
  SyncthingOverviewBundle,
  SyncthingPendingFolder,
} from "@/core/api/syncthingTypes"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { folderStateInfo, folderTypeLabel, formatBytes, formatShortIso, generateFolderId } from "./format"
import { SyncthingFolderDrawer, SyncthingIgnoresModal } from "./SyncthingFolderDrawer"

interface Props {
  bundle: SyncthingOverviewBundle
  onRefresh: () => void
}

export function SyncthingFoldersTab({ bundle, onRefresh }: Props) {
  const { message } = App.useApp()
  const isMobile = useIsMobile()
  const [busyId, setBusyId] = useState<string | null>(null)
  const [drawerState, setDrawerState] = useState<{ open: boolean; isNew: boolean; folder: SyncthingFolderConfig | null }>({
    open: false,
    isNew: false,
    folder: null,
  })
  const [ignoresFolder, setIgnoresFolder] = useState<SyncthingFolderConfig | null>(null)
  const [errorModal, setErrorModal] = useState<{ title: string; items: Array<{ path: string; error: string }> } | null>(null)

  const myId = bundle.systemStatus.myID
  const remoteDevices = bundle.devices.filter((d) => d.deviceID !== myId)
  const deviceNameMap = new Map(remoteDevices.map((d) => [d.deviceID, d.name || d.deviceID.slice(0, 7)]))

  const runFolderOp = async (id: string, label: string, fn: () => Promise<unknown>) => {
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

  const openNewFolder = (pending?: SyncthingPendingFolder) => {
    const baseDir = bundle.systemStatus.tilde || "/storage/emulated/0"
    const initial: SyncthingFolderConfig = {
      id: pending ? pending.folderID : generateFolderId(),
      label: pending ? pending.label : "",
      path: pending ? `${baseDir}/${pending.label}` : `${baseDir}/`,
      type: pending?.receiveEncrypted ? "receiveencrypted" : "sendreceive",
      paused: false,
      ignorePerms: true,
      ignoreDelete: false,
      rescanIntervalS: 3600,
      fsWatcherEnabled: true,
      fsWatcherDelayS: 10,
      order: "random",
      minDiskFree: { value: 1, unit: "%" },
      versioning: { type: "", params: {} },
      devices: pending ? [{ deviceID: pending.offeredByDeviceID }] : [],
    }
    setDrawerState({ open: true, isNew: true, folder: initial })
  }

  const openErrors = async (f: SyncthingFolderConfig) => {
    try {
      const res = await syncthingApi.getFolderErrors(f.id)
      setErrorModal({ title: f.label || f.id, items: res.errors ?? [] })
    } catch (err) {
      message.error(err instanceof Error ? err.message : "查询目录错误失败")
    }
  }

  const columns: ColumnsType<SyncthingFolderConfig> = [
    {
      title: "目录",
      key: "name",
      width: 240,
      render: (_, f) => (
        <div className="flex min-w-0 flex-col gap-0.5">
          <div className="flex items-center gap-1.5">
            <Typography.Text strong className="truncate">
              {f.label || f.id}
            </Typography.Text>
            <Tag className="!m-0 !text-[11px]">{folderTypeLabel(f.type)}</Tag>
          </div>
          <Typography.Text type="secondary" className="mono truncate text-xs">
            {f.id}
          </Typography.Text>
          <Tooltip title={f.path}>
            <Typography.Text type="secondary" className="mono truncate text-xs">
              {f.path}
            </Typography.Text>
          </Tooltip>
        </div>
      ),
    },
    {
      title: "状态",
      key: "state",
      width: 170,
      render: (_, f) => {
        const st = bundle.folderStatuses[f.id]
        const info = folderStateInfo(st?.state ?? "unknown", f.paused)
        const pct =
          st && st.globalBytes > 0 ? Math.min(100, Math.floor((st.inSyncBytes * 100) / st.globalBytes)) : 100
        return (
          <div className="flex flex-col gap-1">
            <div className="flex flex-wrap items-center gap-1">
              <Tag color={info.color} className="!m-0">
                {info.text}
                {st?.state === "syncing" ? ` ${pct}%` : ""}
              </Tag>
              {st?.ignorePatterns && <Tag className="!m-0 !text-[11px]">含忽略</Tag>}
            </div>
            {st?.state === "syncing" && <Progress percent={pct} size="small" showInfo={false} />}
            {(st?.error || st?.invalid || (st?.pullErrors ?? 0) > 0) && (
              <Button
                type="link"
                danger
                size="small"
                className="!h-auto !p-0 !text-left !text-xs"
                onClick={() => openErrors(f)}
              >
                {st?.invalid || st?.error || `拉取错误 ${st?.pullErrors} 项`}
              </Button>
            )}
            {f.type === "receiveonly" && (st?.receiveOnlyTotalItems ?? 0) > 0 && (
              <Popconfirm
                title="确认还原本地更改？"
                description="将永久丢弃并回滚该仅接收目录中的本地新增与修改文件，不可撤销。"
                okText="确认还原"
                okButtonProps={{ danger: true }}
                onConfirm={() => runFolderOp(f.id, "还原本地更改", () => syncthingApi.revertFolder(f.id))}
              >
                <Button size="small" danger icon={<RollbackOutlined />} loading={busyId === f.id}>
                  还原更改 ({st?.receiveOnlyTotalItems})
                </Button>
              </Popconfirm>
            )}
            {f.type === "sendonly" && (st?.needTotalItems ?? 0) > 0 && (
              <Popconfirm
                title="确认覆盖远端更改？"
                description="将以本机仅发送目录为准强制覆盖其他远端设备的变更，不可撤销。"
                okText="确认覆盖"
                okButtonProps={{ danger: true }}
                onConfirm={() => runFolderOp(f.id, "覆盖远端更改", () => syncthingApi.overrideFolder(f.id))}
              >
                <Button size="small" danger loading={busyId === f.id}>
                  覆盖远端 ({st?.needTotalItems})
                </Button>
              </Popconfirm>
            )}
          </div>
        )
      },
    },
    {
      title: "本地 / 全局 / 待同步",
      key: "stats",
      width: 220,
      render: (_, f) => {
        const st = bundle.folderStatuses[f.id]
        const stat = bundle.folderStats[f.id]
        return (
          <div className="flex flex-col gap-0.5 text-xs">
            <div>
              本地: {st?.localFiles ?? 0} 文件 ({formatBytes(st?.localBytes ?? 0)})
            </div>
            <div>
              全局: {st?.globalFiles ?? 0} 文件 ({formatBytes(st?.globalBytes ?? 0)})
            </div>
            {(st?.needTotalItems ?? 0) > 0 && (
              <Typography.Text type="warning">
                待同步: {st?.needTotalItems} 项 ({formatBytes(st?.needBytes ?? 0)})
              </Typography.Text>
            )}
            {stat?.lastScan && <div className="opacity-60">扫描: {formatShortIso(stat.lastScan)}</div>}
          </div>
        )
      },
    },
    {
      title: "共享设备",
      key: "devices",
      width: 180,
      render: (_, f) => {
        const names = f.devices
          .filter((d) => d.deviceID !== myId)
          .map((d) => deviceNameMap.get(d.deviceID) ?? d.deviceID.slice(0, 7))
        if (names.length === 0) return <Typography.Text type="secondary">未共享</Typography.Text>
        return (
          <div className="flex flex-wrap gap-1">
            {names.map((n) => (
              <Tag key={n} className="!m-0 !text-[11px]">
                {n}
              </Tag>
            ))}
          </div>
        )
      },
    },
    {
      title: "操作",
      key: "actions",
      width: 140,
      render: (_, f) => {
        const menuItems: MenuProps["items"] = [
          {
            key: "scan",
            label: "立即扫描",
            disabled: f.paused,
            onClick: () => runFolderOp(f.id, "触发扫描", () => syncthingApi.scanFolder(f.id)),
          },
          {
            key: "toggle-pause",
            label: f.paused ? "恢复同步" : "暂停同步",
            onClick: () =>
              runFolderOp(f.id, f.paused ? "恢复目录" : "暂停目录", () =>
                syncthingApi.setFolderPaused(f.id, !f.paused),
              ),
          },
          {
            key: "ignores",
            label: "忽略规则 (.stignore)",
            onClick: () => setIgnoresFolder(f),
          },
        ]
        return (
          <Space size={8}>
            <Button
              size="small"
              type="link"
              className="!h-auto !px-0"
              onClick={() => setDrawerState({ open: true, isNew: false, folder: f })}
            >
              编辑
            </Button>
            <Dropdown menu={{ items: menuItems }} trigger={["click"]}>
              <Button size="small" type="link" loading={busyId === f.id} className="!h-auto !px-0">
                更多 <DownOutlined />
              </Button>
            </Dropdown>
          </Space>
        )
      },
    },
  ]

  return (
    <div className="flex flex-col gap-3">
      {bundle.pendingFolders.map((p) => (
        <Alert
          key={`${p.folderID}:${p.offeredByDeviceID}`}
          type="info"
          showIcon
          title={`设备「${p.offeredByDeviceName}」共享了目录「${p.label}」(${p.folderID})`}
          action={
            <Space>
              <Button size="small" type="primary" onClick={() => openNewFolder(p)}>
                添加目录
              </Button>
              <Button
                size="small"
                onClick={() =>
                  runFolderOp(p.folderID, "忽略共享目录", () =>
                    syncthingApi.dismissPendingFolder(p.folderID, p.offeredByDeviceID),
                  )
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
          共 {bundle.folders.length} 个同步目录
        </Typography.Text>
        <Button type="primary" size="small" icon={<PlusOutlined />} onClick={() => openNewFolder()}>
          添加目录
        </Button>
      </div>

      {isMobile ? (
        bundle.folders.length === 0 ? (
          <Empty description="暂无同步目录" />
        ) : (
          <div className="flex flex-col gap-2.5">
            {bundle.folders.map((f) => {
              const st = bundle.folderStatuses[f.id]
              const info = folderStateInfo(st?.state ?? "unknown", f.paused)
              return (
                <Card key={f.id} size="small">
                  <div className="flex flex-col gap-2 text-xs">
                    <div className="flex items-center justify-between gap-2">
                      <Typography.Text strong className="truncate">
                        {f.label || f.id}
                      </Typography.Text>
                      <Tag color={info.color} className="!m-0">
                        {info.text}
                      </Tag>
                    </div>
                    <div className="mono break-all opacity-65">{f.path}</div>
                    <div className="flex flex-wrap gap-2 opacity-80">
                      <span>{folderTypeLabel(f.type)}</span>
                      <span>本地 {st?.localFiles ?? 0} ({formatBytes(st?.localBytes ?? 0)})</span>
                      <span>全局 {st?.globalFiles ?? 0} ({formatBytes(st?.globalBytes ?? 0)})</span>
                    </div>
                    <Space size={8}>
                      <Button
                        size="small"
                        type="link"
                        className="!h-auto !px-0"
                        onClick={() => setDrawerState({ open: true, isNew: false, folder: f })}
                      >
                        编辑
                      </Button>
                      <Dropdown
                        menu={{
                          items: [
                            {
                              key: "scan",
                              label: "立即扫描",
                              disabled: f.paused,
                              onClick: () => runFolderOp(f.id, "扫描", () => syncthingApi.scanFolder(f.id)),
                            },
                            {
                              key: "pause",
                              label: f.paused ? "恢复同步" : "暂停同步",
                              onClick: () =>
                                runFolderOp(f.id, f.paused ? "恢复" : "暂停", () =>
                                  syncthingApi.setFolderPaused(f.id, !f.paused),
                                ),
                            },
                            {
                              key: "ignores",
                              label: "忽略规则",
                              onClick: () => setIgnoresFolder(f),
                            },
                          ],
                        }}
                        trigger={["click"]}
                      >
                        <Button size="small" type="link" className="!h-auto !px-0">
                          更多 <DownOutlined />
                        </Button>
                      </Dropdown>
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
          rowKey="id"
          dataSource={bundle.folders}
          columns={columns}
          pagination={false}
          scroll={{ x: 960 }}
          locale={{ emptyText: "暂无同步目录" }}
        />
      )}

      <SyncthingFolderDrawer
        open={drawerState.open}
        isNew={drawerState.isNew}
        initial={drawerState.folder}
        myDeviceId={myId}
        remoteDevices={remoteDevices}
        onClose={() => setDrawerState((s) => ({ ...s, open: false }))}
        onSaved={onRefresh}
      />
      <SyncthingIgnoresModal
        folder={ignoresFolder}
        onClose={() => setIgnoresFolder(null)}
        onSaved={onRefresh}
      />
      <Modal
        open={Boolean(errorModal)}
        onCancel={() => setErrorModal(null)}
        footer={null}
        title={`同步错误 · ${errorModal?.title ?? ""}`}
      >
        {errorModal && errorModal.items.length === 0 ? (
          <Empty description="暂无拉取错误记录" />
        ) : (
          <div className="flex max-h-96 flex-col gap-2 overflow-y-auto text-xs">
            {errorModal?.items.map((item, idx) => (
              <div key={`${item.path}-${idx}`} className="rounded border border-black/10 p-2 dark:border-white/10">
                <div className="mono font-medium">{item.path}</div>
                <Typography.Text type="danger">{item.error}</Typography.Text>
              </div>
            ))}
          </div>
        )}
      </Modal>
    </div>
  )
}

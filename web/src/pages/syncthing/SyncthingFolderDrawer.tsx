import { useEffect, useState } from "react"
import {
  Alert,
  App,
  Button,
  Checkbox,
  Drawer,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Select,
  Space,
  Switch,
  Tag,
} from "antd"
import { syncthingApi } from "@/core/api/syncthingApi"
import type { SyncthingDeviceConfig, SyncthingFolderConfig } from "@/core/api/syncthingTypes"
import { generateFolderId } from "./format"

interface FolderDrawerProps {
  open: boolean
  isNew: boolean
  initial: SyncthingFolderConfig | null
  myDeviceId: string
  remoteDevices: SyncthingDeviceConfig[]
  onClose: () => void
  onSaved: () => void
}

interface FolderFormValues {
  id: string
  label: string
  path: string
  type: string
  paused: boolean
  ignorePerms: boolean
  ignoreDelete: boolean
  fsWatcherEnabled: boolean
  fsWatcherDelayS: number
  rescanIntervalS: number
  order: string
  minDiskFreeValue: number
  versioningType: string
  versioningParam: string
  deviceIds: string[]
}

export function SyncthingFolderDrawer({
  open,
  isNew,
  initial,
  myDeviceId,
  remoteDevices,
  onClose,
  onSaved,
}: FolderDrawerProps) {
  const { message } = App.useApp()
  const [form] = Form.useForm<FolderFormValues>()
  const [saving, setSaving] = useState(false)
  const versioningType = Form.useWatch("versioningType", form) ?? ""

  useEffect(() => {
    if (!open || !initial) return
    const vt = initial.versioning?.type ?? ""
    const params = initial.versioning?.params ?? {}
    form.setFieldsValue({
      id: initial.id || generateFolderId(),
      label: initial.label ?? "",
      path: initial.path ?? "",
      type: initial.type || "sendreceive",
      paused: Boolean(initial.paused),
      ignorePerms: initial.ignorePerms ?? true,
      ignoreDelete: Boolean(initial.ignoreDelete),
      fsWatcherEnabled: initial.fsWatcherEnabled ?? true,
      fsWatcherDelayS: initial.fsWatcherDelayS ?? 10,
      rescanIntervalS: initial.rescanIntervalS ?? 3600,
      order: initial.order || "random",
      minDiskFreeValue: initial.minDiskFree?.value ?? 1,
      versioningType: vt,
      versioningParam:
        vt === "trashcan"
          ? (params.cleanoutDays ?? "30")
          : vt === "simple"
            ? (params.keep ?? "5")
            : vt === "staggered"
              ? (params.maxAge ?? "31536000")
              : "",
      deviceIds: (initial.devices ?? []).map((d) => d.deviceID).filter((id) => id !== myDeviceId),
    })
  }, [open, initial, myDeviceId, form])

  const handleSave = async () => {
    if (!initial) return
    let values: FolderFormValues
    try {
      values = await form.validateFields()
    } catch {
      return
    }
    setSaving(true)
    try {
      const existingRefs = new Map((initial.devices ?? []).map((d) => [d.deviceID, d]))
      const devices = values.deviceIds.map((id) => existingRefs.get(id) ?? { deviceID: id })
      const prevVerType = initial.versioning?.type ?? ""
      const sameVerType = values.versioningType === prevVerType
      const verParams: Record<string, string> = sameVerType ? { ...(initial.versioning?.params ?? {}) } : {}
      if (values.versioningType === "trashcan") verParams.cleanoutDays = values.versioningParam || "0"
      if (values.versioningType === "simple") verParams.keep = values.versioningParam || "5"
      if (values.versioningType === "staggered") verParams.maxAge = values.versioningParam || "31536000"

      const next: SyncthingFolderConfig = {
        ...initial,
        id: values.id.trim(),
        label: values.label.trim(),
        path: values.path.trim(),
        type: values.type,
        paused: values.paused,
        ignorePerms: values.ignorePerms,
        ignoreDelete: values.ignoreDelete,
        fsWatcherEnabled: values.fsWatcherEnabled,
        fsWatcherDelayS: values.fsWatcherDelayS,
        rescanIntervalS: values.rescanIntervalS,
        order: values.order,
        minDiskFree: { value: values.minDiskFreeValue, unit: initial.minDiskFree?.unit || "%" },
        versioning: sameVerType
          ? { ...(initial.versioning ?? {}), type: values.versioningType, params: verParams }
          : { type: values.versioningType, params: verParams },
        devices,
      }
      await syncthingApi.upsertFolder(next, isNew, myDeviceId)
      message.success(isNew ? "已添加同步目录" : "目录配置已保存")
      onSaved()
      onClose()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "保存目录失败")
    } finally {
      setSaving(false)
    }
  }

  const handleDelete = async () => {
    if (!initial) return
    setSaving(true)
    try {
      await syncthingApi.deleteFolder(initial.id)
      message.success("已移除同步目录配置")
      onSaved()
      onClose()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "移除目录失败")
    } finally {
      setSaving(false)
    }
  }

  return (
    <Drawer
      open={open}
      onClose={onClose}
      closable={!saving}
      keyboard={!saving}
      mask={{ closable: !saving }}
      title={isNew ? "添加同步目录" : `编辑目录 · ${initial?.label || initial?.id || ""}`}
      size={520}
      extra={
        <Space>
          {!isNew && (
            <Popconfirm
              title="确认移除该同步目录？"
              description="仅从 Syncthing 配置中移除，不会删除手机本地文件。"
              onConfirm={handleDelete}
            >
              <Button danger loading={saving}>
                移除
              </Button>
            </Popconfirm>
          )}
          <Button type="primary" loading={saving} onClick={handleSave}>
            保存
          </Button>
        </Space>
      }
    >
      <Form form={form} layout="vertical" size="middle">
        <Form.Item name="label" label="目录名称（Label）">
          <Input placeholder="例如：相册备份" />
        </Form.Item>
        <Form.Item label="目录 ID" required>
          <Space.Compact className="w-full">
            <Form.Item name="id" noStyle rules={[{ required: true, message: "请输入目录 ID" }]}>
              <Input disabled={!isNew} className="mono" />
            </Form.Item>
            {isNew && (
              <Button onClick={() => form.setFieldValue("id", generateFolderId())}>随机</Button>
            )}
          </Space.Compact>
        </Form.Item>
        <Form.Item name="path" label="手机本地路径" rules={[{ required: true, message: "请输入路径" }]}>
          <Input className="mono" placeholder="/storage/emulated/0/Documents/Sync" />
        </Form.Item>
        <Form.Item name="type" label="目录类型">
          <Select
            options={[
              { value: "sendreceive", label: "发送与接收" },
              { value: "sendonly", label: "仅发送" },
              { value: "receiveonly", label: "仅接收" },
              { value: "receiveencrypted", label: "接收加密" },
            ]}
          />
        </Form.Item>
        <Form.Item name="deviceIds" label="共享设备">
          <Checkbox.Group
            className="flex flex-col gap-1.5"
            options={remoteDevices.map((d) => ({
              value: d.deviceID,
              label: `${d.name || d.deviceID.slice(0, 7)} (${d.deviceID.slice(0, 7)})`,
            }))}
          />
        </Form.Item>
        <div className="grid grid-cols-2 gap-3">
          <Form.Item name="paused" label="暂停同步" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="fsWatcherEnabled" label="监听文件变更" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="ignorePerms" label="忽略权限（Android 推荐）" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="ignoreDelete" label="忽略远端删除" valuePropName="checked">
            <Switch />
          </Form.Item>
        </div>
        <div className="grid grid-cols-3 gap-3">
          <Form.Item name="rescanIntervalS" label="扫描间隔(秒)">
            <InputNumber min={0} className="!w-full" />
          </Form.Item>
          <Form.Item name="fsWatcherDelayS" label="监听延迟(秒)">
            <InputNumber min={1} className="!w-full" />
          </Form.Item>
          <Form.Item name="minDiskFreeValue" label="最小剩余空间(%)">
            <InputNumber min={0} step={0.5} className="!w-full" />
          </Form.Item>
        </div>
        <Form.Item name="order" label="拉取顺序">
          <Select
            options={[
              { value: "random", label: "随机" },
              { value: "alphabetic", label: "按名称" },
              { value: "smallestFirst", label: "小文件优先" },
              { value: "largestFirst", label: "大文件优先" },
              { value: "oldestFirst", label: "最旧优先" },
              { value: "newestFirst", label: "最新优先" },
            ]}
          />
        </Form.Item>
        <Form.Item name="versioningType" label="文件版本控制">
          <Select
            options={[
              { value: "", label: "不保留版本" },
              { value: "trashcan", label: "回收站版本控制" },
              { value: "simple", label: "简易版本控制" },
              { value: "staggered", label: "阶梯版本控制" },
              ...(initial?.versioning?.type &&
              !["", "trashcan", "simple", "staggered"].includes(initial.versioning.type)
                ? [{ value: initial.versioning.type, label: `保留现有模式 (${initial.versioning.type})` }]
                : []),
            ]}
          />
        </Form.Item>
        {versioningType && ["trashcan", "simple", "staggered"].includes(versioningType) && (
          <Form.Item
            name="versioningParam"
            label={
              versioningType === "trashcan"
                ? "自动清理天数（0 为不清理）"
                : versioningType === "simple"
                  ? "保留旧版本份数"
                  : "最长保留秒数（0 为永久）"
            }
          >
            <Input />
          </Form.Item>
        )}
      </Form>
    </Drawer>
  )
}

interface IgnoresModalProps {
  folder: SyncthingFolderConfig | null
  onClose: () => void
  onSaved: () => void
}

const IGNORE_PRESETS = ["(?d).DS_Store", "(?d)Thumbs.db", "*.tmp", "*.part", ".trashed-*"]

export function SyncthingIgnoresModal({ folder, onClose, onSaved }: IgnoresModalProps) {
  const { message } = App.useApp()
  const [content, setContent] = useState("")
  const [loading, setLoading] = useState(false)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [saving, setSaving] = useState(false)

  useEffect(() => {
    if (!folder) {
      setContent("")
      setLoadError(null)
      setLoading(false)
      return
    }
    let active = true
    setContent("")
    setLoadError(null)
    setLoading(true)
    syncthingApi
      .getFolderIgnores(folder.id)
      .then((res) => {
        if (active) setContent((res.ignore ?? []).join("\n"))
      })
      .catch((err) => {
        if (active) {
          const msg = err instanceof Error ? err.message : "读取忽略规则失败"
          setLoadError(msg)
          message.error(msg)
        }
      })
      .finally(() => {
        if (active) setLoading(false)
      })
    return () => {
      active = false
    }
  }, [folder, message])

  const inputDisabled = loading || Boolean(loadError) || saving

  const handleSave = async () => {
    if (!folder || loading || loadError || saving) return
    setSaving(true)
    try {
      const lines = content.trim() ? content.split(/\r?\n/) : []
      await syncthingApi.saveFolderIgnores(folder.id, lines)
      message.success("忽略规则已保存")
      onSaved()
      onClose()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "保存忽略规则失败")
    } finally {
      setSaving(false)
    }
  }

  return (
    <Modal
      open={Boolean(folder)}
      onCancel={() => {
        if (!saving) onClose()
      }}
      closable={!saving}
      keyboard={!saving}
      mask={{ closable: !saving }}
      onOk={handleSave}
      confirmLoading={saving}
      okButtonProps={{ disabled: loading || Boolean(loadError) }}
      okText="保存"
      title={`忽略规则 (.stignore) · ${folder?.label || folder?.id || ""}`}
    >
      {loadError && <Alert type="error" showIcon title={loadError} className="mb-2" />}
      <div className="mb-2 flex flex-wrap gap-1.5">
        {IGNORE_PRESETS.map((preset) => (
          <Tag
            key={preset}
            className={inputDisabled ? "cursor-not-allowed opacity-50" : "cursor-pointer"}
            onClick={() => {
              if (inputDisabled) return
              const existing = content.split(/\r?\n/).map((s) => s.trim())
              if (!existing.includes(preset)) {
                setContent((prev) => (prev.trim() ? `${prev.trimEnd()}\n${preset}` : preset))
              }
            }}
          >
            + {preset}
          </Tag>
        ))}
      </div>
      <Input.TextArea
        rows={10}
        disabled={inputDisabled}
        value={content}
        onChange={(e) => setContent(e.target.value)}
        placeholder="每行一条 .stignore 匹配规则"
        className="mono"
      />
    </Modal>
  )
}

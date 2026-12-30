import { useEffect, useState } from "react"
import {
  App,
  Button,
  Checkbox,
  Drawer,
  Form,
  Input,
  InputNumber,
  Popconfirm,
  Select,
  Space,
  Switch,
} from "antd"
import { syncthingApi } from "@/core/api/syncthingApi"
import type { SyncthingDeviceConfig, SyncthingFolderConfig } from "@/core/api/syncthingTypes"
import { isLikelyValidDeviceId, normalizeDeviceId } from "./format"

interface DeviceDrawerProps {
  open: boolean
  isNew: boolean
  initial: SyncthingDeviceConfig | null
  initialSharedFolderIds: string[]
  folders: SyncthingFolderConfig[]
  onClose: () => void
  onSaved: () => void
}

interface DeviceFormValues {
  deviceID: string
  name: string
  addressesText: string
  compression: string
  paused: boolean
  introducer: boolean
  autoAcceptFolders: boolean
  untrusted: boolean
  maxSendKbps: number
  maxRecvKbps: number
  sharedFolderIds: string[]
}

export function SyncthingDeviceDrawer({
  open,
  isNew,
  initial,
  initialSharedFolderIds,
  folders,
  onClose,
  onSaved,
}: DeviceDrawerProps) {
  const { message } = App.useApp()
  const [form] = Form.useForm<DeviceFormValues>()
  const [saving, setSaving] = useState(false)

  useEffect(() => {
    if (!open || !initial) return
    form.setFieldsValue({
      deviceID: initial.deviceID ?? "",
      name: initial.name ?? "",
      addressesText: (initial.addresses?.length ? initial.addresses : ["dynamic"]).join(", "),
      compression: initial.compression || "metadata",
      paused: Boolean(initial.paused),
      introducer: Boolean(initial.introducer),
      autoAcceptFolders: Boolean(initial.autoAcceptFolders),
      untrusted: Boolean(initial.untrusted),
      maxSendKbps: initial.maxSendKbps ?? 0,
      maxRecvKbps: initial.maxRecvKbps ?? 0,
      sharedFolderIds: initialSharedFolderIds,
    })
  }, [open, initial, initialSharedFolderIds, form])

  const handleSave = async () => {
    if (!initial) return
    let values: DeviceFormValues
    try {
      values = await form.validateFields()
    } catch {
      return
    }
    const normalizedId = normalizeDeviceId(values.deviceID)
    if (!isLikelyValidDeviceId(normalizedId)) {
      message.error("Device ID 格式无效，请检查后重试")
      return
    }
    setSaving(true)
    try {
      const addresses = values.addressesText
        .split(/[,\n]/)
        .map((s) => s.trim())
        .filter(Boolean)
      const next: SyncthingDeviceConfig = {
        ...initial,
        deviceID: normalizedId,
        name: values.name.trim(),
        addresses: addresses.length > 0 ? addresses : ["dynamic"],
        compression: values.compression,
        paused: values.paused,
        introducer: values.introducer,
        autoAcceptFolders: values.autoAcceptFolders,
        untrusted: values.untrusted,
        maxSendKbps: values.maxSendKbps ?? 0,
        maxRecvKbps: values.maxRecvKbps ?? 0,
      }
      await syncthingApi.upsertDevice(next, values.sharedFolderIds, isNew)
      message.success(isNew ? "已添加远端设备" : "设备配置已保存")
      onSaved()
      onClose()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "保存设备失败")
    } finally {
      setSaving(false)
    }
  }

  const handleDelete = async () => {
    if (!initial) return
    setSaving(true)
    try {
      await syncthingApi.deleteDevice(initial.deviceID)
      message.success("已移除远端设备")
      onSaved()
      onClose()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "移除设备失败")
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
      title={isNew ? "添加远端设备" : `编辑设备 · ${initial?.name || initial?.deviceID.slice(0, 7) || ""}`}
      size={500}
      extra={
        <Space>
          {!isNew && (
            <Popconfirm title="确认移除该远端设备？" onConfirm={handleDelete}>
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
        <Form.Item
          name="deviceID"
          label="Device ID"
          rules={[{ required: true, message: "请输入 Device ID" }]}
        >
          <Input.TextArea disabled={!isNew} rows={2} className="mono" placeholder="粘贴 56 位 Syncthing Device ID" />
        </Form.Item>
        <Form.Item name="name" label="设备名称">
          <Input placeholder="例如：办公室 PC" />
        </Form.Item>
        <Form.Item name="addressesText" label="连接地址（逗号分隔，默认 dynamic）">
          <Input placeholder="dynamic, tcp://192.168.1.2:22000" />
        </Form.Item>
        <Form.Item name="compression" label="传输压缩">
          <Select
            options={[
              { value: "metadata", label: "仅元数据" },
              { value: "always", label: "全部数据" },
              { value: "never", label: "不压缩" },
            ]}
          />
        </Form.Item>
        <Form.Item name="sharedFolderIds" label="共享目录">
          <Checkbox.Group
            className="flex flex-col gap-1.5"
            options={folders.map((f) => ({
              value: f.id,
              label: `${f.label || f.id} (${f.id})`,
            }))}
          />
        </Form.Item>
        <div className="grid grid-cols-2 gap-3">
          <Form.Item name="maxSendKbps" label="上传限速 (KB/s, 0=不限)">
            <InputNumber min={0} className="!w-full" />
          </Form.Item>
          <Form.Item name="maxRecvKbps" label="下载限速 (KB/s, 0=不限)">
            <InputNumber min={0} className="!w-full" />
          </Form.Item>
        </div>
        <div className="grid grid-cols-2 gap-3">
          <Form.Item name="paused" label="暂停同步" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="introducer" label="介绍人 (Introducer)" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="autoAcceptFolders" label="自动接受共享目录" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="untrusted" label="不受信任 (加密)" valuePropName="checked">
            <Switch />
          </Form.Item>
        </div>
      </Form>
    </Drawer>
  )
}

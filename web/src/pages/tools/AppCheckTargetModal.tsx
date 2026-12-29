import { useEffect, useState } from "react"
import { AutoComplete, Form, Input, InputNumber, Modal, Switch, Typography } from "antd"
import { useQuery } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { AppCheckTarget } from "@/core/api/toolsTypes"

interface TargetFormValues {
  name: string
  packageName: string
  checkNotification: boolean
  filePathTemplate: string
  maxFileAgeSeconds: number
  tcpHost: string
  tcpPort: number
  enabled: boolean
}

interface AppCheckTargetModalProps {
  open: boolean
  editing: AppCheckTarget | null
  confirmLoading: boolean
  onCancel: () => void
  onSubmit: (payload: Partial<AppCheckTarget>) => void
}

export function AppCheckTargetModal({
  open,
  editing,
  confirmLoading,
  onCancel,
  onSubmit,
}: AppCheckTargetModalProps) {
  const [form] = Form.useForm<TargetFormValues>()
  const [includeSystemApps, setIncludeSystemApps] = useState(false)

  const appsQuery = useQuery({
    queryKey: ["tools", "installed-apps", includeSystemApps],
    queryFn: ({ signal }) =>
      debugApi.listInstalledApps({ includeSystem: includeSystemApps }, { signal }),
    enabled: open,
    staleTime: 60_000,
  })

  // 仅在弹窗打开或切换目标 ID 时初始化表单，避免后台列表刷新覆写草稿
  useEffect(() => {
    if (!open) return
    form.setFieldsValue({
      name: editing?.name ?? "",
      packageName: editing?.packageName ?? "",
      checkNotification: editing?.checkNotification ?? true,
      filePathTemplate: editing?.filePathTemplate ?? "",
      maxFileAgeSeconds: editing?.maxFileAgeSeconds ?? 0,
      tcpHost: editing?.tcpHost ?? "",
      tcpPort: editing?.tcpPort ?? 0,
      enabled: editing?.enabled ?? true,
    })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, editing?.id, form])

  const appOptions = (appsQuery.data?.apps ?? []).map((app) => ({
    value: app.packageName,
    label: (
      <div className="flex items-center justify-between gap-2 text-xs">
        <span className="truncate font-medium">{app.appName}</span>
        <span className="mono truncate text-black/50 dark:text-white/50">{app.packageName}</span>
      </div>
    ),
    searchText: `${app.appName} ${app.packageName}`.toLowerCase(),
    appName: app.appName,
  }))

  const handleOk = async () => {
    try {
      const values = await form.validateFields()
      onSubmit({ id: editing?.id, ...values })
    } catch {
      // 表单校验未通过时 Antd 已在字段下方提示，避免产生未捕获 Promise rejection
    }
  }

  return (
    <Modal
      title={editing ? "编辑检查项" : "新增检查项"}
      open={open}
      onCancel={() => {
        if (!confirmLoading) onCancel()
      }}
      closable={!confirmLoading}
      keyboard={!confirmLoading}
      mask={{ closable: !confirmLoading }}
      onOk={() => void handleOk()}
      confirmLoading={confirmLoading}
      destroyOnHidden
    >
      <Form form={form} layout="vertical" size="small">
        <div className="mb-2 flex items-center justify-between">
          <Typography.Text type="secondary" className="text-xs">
            可在下方包名栏输入关键字从已安装应用中选择
          </Typography.Text>
          <span className="flex items-center gap-1.5 text-xs">
            <Switch size="small" checked={includeSystemApps} onChange={setIncludeSystemApps} />
            <span>含系统应用</span>
          </span>
        </div>
        <Form.Item name="packageName" label="应用包名（支持搜索选择或手动输入）">
          <AutoComplete
            allowClear
            options={appOptions}
            filterOption={(input, option) =>
              (option?.searchText ?? "").includes(input.trim().toLowerCase())
            }
            onSelect={(value, option) => {
              if (!form.getFieldValue("name")?.trim() && option?.appName) {
                form.setFieldValue("name", option.appName)
              }
              form.setFieldValue("packageName", value)
            }}
            placeholder="搜索应用名或输入包名，如 com.mendhak.gpslogger"
          />
        </Form.Item>
        <Form.Item name="name" label="显示名称" rules={[{ required: true, message: "请输入名称" }]}>
          <Input placeholder="例如：GPSLogger / Automate" />
        </Form.Item>
        <Form.Item name="checkNotification" label="检查常驻前台通知" valuePropName="checked">
          <Switch />
        </Form.Item>
        <Form.Item name="filePathTemplate" label="文件路径或日期模板（支持 {yyyyMMdd}）">
          <Input
            placeholder="/storage/emulated/0/Documents/GpsLogger/{yyyyMMdd}.gpx"
            className="mono"
          />
        </Form.Item>
        <Form.Item name="maxFileAgeSeconds" label="文件最大允许未更新秒数（0 表示仅检查存在）">
          <InputNumber min={0} className="!w-full" />
        </Form.Item>
        <div className="grid grid-cols-2 gap-3">
          <Form.Item name="tcpHost" label="TCP 探活主机">
            <Input placeholder="127.0.0.1" className="mono" />
          </Form.Item>
          <Form.Item name="tcpPort" label="TCP 端口（0 表示不检查）">
            <InputNumber min={0} max={65535} className="!w-full" />
          </Form.Item>
        </div>
        <Form.Item name="enabled" label="启用" valuePropName="checked">
          <Switch />
        </Form.Item>
      </Form>
    </Modal>
  )
}

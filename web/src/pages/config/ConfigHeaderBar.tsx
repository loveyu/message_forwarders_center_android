import { Button, Checkbox, Popconfirm, Space, Typography } from "antd"
import { CheckCircleOutlined, ReloadOutlined, SaveOutlined } from "@ant-design/icons"

interface ConfigHeaderBarProps {
  isMobile: boolean
  persist: boolean
  isDirty: boolean
  isConfigBusy: boolean
  reloading: boolean
  validating: boolean
  applying: boolean
  onPersistChange: (checked: boolean) => void
  onReload: () => void
  onValidate: () => void
  onApply: () => void
}

/** 配置编辑页顶部标题与操作栏（重读、仅校验、热加载/持久化）。 */
export function ConfigHeaderBar({
  isMobile,
  persist,
  isDirty,
  isConfigBusy,
  reloading,
  validating,
  applying,
  onPersistChange,
  onReload,
  onValidate,
  onApply,
}: ConfigHeaderBarProps) {
  const btnSize = isMobile ? "small" : "middle"

  return (
    <div className="flex flex-wrap items-center justify-between gap-2">
      <Typography.Title level={4} className="!mb-0">
        配置编辑与备份
      </Typography.Title>
      <Space wrap size={isMobile ? 6 : 8}>
        <Checkbox checked={persist} onChange={(e) => onPersistChange(e.target.checked)}>
          保存持久化到设备
        </Checkbox>
        {isDirty ? (
          <Popconfirm
            title="当前编辑器有未保存修改，确认从设备重新读取并覆盖？"
            onConfirm={onReload}
            disabled={reloading || isConfigBusy}
          >
            <Button
              size={btnSize}
              icon={<ReloadOutlined />}
              loading={reloading}
              disabled={isConfigBusy}
            >
              重新读取设备配置
            </Button>
          </Popconfirm>
        ) : (
          <Button
            size={btnSize}
            icon={<ReloadOutlined />}
            loading={reloading}
            disabled={isConfigBusy}
            onClick={onReload}
          >
            重新读取设备配置
          </Button>
        )}
        <Button
          size={btnSize}
          icon={<CheckCircleOutlined />}
          loading={validating}
          disabled={isConfigBusy}
          onClick={onValidate}
        >
          仅校验
        </Button>
        <Popconfirm
          title={
            persist
              ? "确认校验、热加载并持久化覆盖设备配置？"
              : "确认校验并临时热加载配置（不持久化）？"
          }
          disabled={isConfigBusy}
          onConfirm={onApply}
        >
          <Button
            size={btnSize}
            type="primary"
            icon={<SaveOutlined />}
            disabled={isConfigBusy}
            loading={applying}
          >
            校验并热加载
          </Button>
        </Popconfirm>
      </Space>
    </div>
  )
}

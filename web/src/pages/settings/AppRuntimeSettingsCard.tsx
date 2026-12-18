import { Card, Divider, Select, Switch, Typography } from "antd"
import type { SettingsSnapshot } from "@/core/api/types"

export function SettingSwitchRow({
  label,
  checked,
  loading,
  disabled,
  onChange,
}: {
  label: string
  checked: boolean
  loading?: boolean
  disabled?: boolean
  onChange: (next: boolean) => void
}) {
  return (
    <div className="flex items-center justify-between gap-3 py-1.5">
      <Typography.Text className="min-w-0 flex-1 break-words">{label}</Typography.Text>
      <Switch
        className="shrink-0"
        checked={checked}
        loading={loading}
        disabled={disabled}
        onChange={onChange}
      />
    </div>
  )
}

interface AppRuntimeSettingsCardProps {
  settings?: SettingsSnapshot
  loading: boolean
  patchingKey?: string
  patchBusy: boolean
  onPatch: (patch: Record<string, unknown>) => void
}

/** 设置页左侧卡片：App 运行与转发开关及主题模式。 */
export function AppRuntimeSettingsCard({
  settings: s,
  loading,
  patchingKey,
  patchBusy,
  onPatch,
}: AppRuntimeSettingsCardProps) {
  return (
    <Card size="small" title="App 运行与转发开关" loading={loading}>
      {s && (
        <div>
          <SettingSwitchRow
            label="启用消息接收 (receivingEnabled)"
            checked={s.receivingEnabled}
            loading={patchingKey === "receivingEnabled"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ receivingEnabled: v })}
          />
          <SettingSwitchRow
            label="启用消息转发 (forwardingEnabled)"
            checked={s.forwardingEnabled}
            loading={patchingKey === "forwardingEnabled"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ forwardingEnabled: v })}
          />
          <SettingSwitchRow
            label="CPU 唤醒锁 (wakeLockEnabled)"
            checked={s.wakeLockEnabled}
            loading={patchingKey === "wakeLockEnabled"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ wakeLockEnabled: v })}
          />
          <SettingSwitchRow
            label="WiFi 锁 (wifiLockEnabled)"
            checked={s.wifiLockEnabled}
            loading={patchingKey === "wifiLockEnabled"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ wifiLockEnabled: v })}
          />
          <Divider className="!my-2" />
          <SettingSwitchRow
            label="开机自启 (autoStart)"
            checked={s.autoStart}
            loading={patchingKey === "autoStart"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ autoStart: v })}
          />
          <SettingSwitchRow
            label="显示底部导航标签 (showTabLabel)"
            checked={s.showTabLabel}
            loading={patchingKey === "showTabLabel"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ showTabLabel: v })}
          />
          <SettingSwitchRow
            label="配置下载忽略 HTTPS 证书 (insecureConfigDownload)"
            checked={s.insecureConfigDownload}
            loading={patchingKey === "insecureConfigDownload"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ insecureConfigDownload: v })}
          />
          <div className="flex items-center justify-between gap-3 py-1.5">
            <Typography.Text className="min-w-0 flex-1">App 主题模式</Typography.Text>
            <Select
              size="small"
              value={s.themeMode}
              style={{ width: 120 }}
              loading={patchingKey === "themeMode"}
              disabled={patchBusy}
              onChange={(v) => onPatch({ themeMode: v })}
              options={[
                { label: "跟随系统", value: "auto" },
                { label: "浅色", value: "light" },
                { label: "深色", value: "dark" },
              ]}
            />
          </div>
        </div>
      )}
    </Card>
  )
}

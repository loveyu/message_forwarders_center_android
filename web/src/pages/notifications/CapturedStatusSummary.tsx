import { Alert } from "antd"
import type { CapturedNotificationStatus } from "@/core/api/types"
import { CAPTURED_STATUS_META, CAPTURED_STATUS_ORDER } from "./notificationHelpers"

interface CapturedStatusSummaryProps {
  hasNotificationAccess?: boolean
  listenerConnected?: boolean
  statusCounts?: Record<CapturedNotificationStatus, number>
  fallbackTotal: number
  selectedStatus?: CapturedNotificationStatus
  onSelectStatus: (status: CapturedNotificationStatus | undefined) => void
}

/**
 * 捕获通知权限状态提示与按处理状态快捷筛选概览条。
 */
export function CapturedStatusSummary({
  hasNotificationAccess,
  listenerConnected,
  statusCounts,
  fallbackTotal,
  selectedStatus,
  onSelectStatus,
}: CapturedStatusSummaryProps) {
  const statusTotal = statusCounts
    ? CAPTURED_STATUS_ORDER.reduce((sum, key) => sum + (statusCounts[key] ?? 0), 0)
    : fallbackTotal

  return (
    <>
      {hasNotificationAccess === false && (
        <Alert
          type="warning"
          showIcon
          title="手机尚未授予系统通知使用权"
          description="请在手机端「捕获通知」页面或系统设置中授予 FlowGate 通知读取权限后，才能监听并记录其他应用通知。"
        />
      )}
      {hasNotificationAccess === true && listenerConnected === false && (
        <Alert
          type="info"
          showIcon
          title="系统通知监听服务当前未连接"
          description="已检测到通知使用权，但 NotificationListenerService 尚未就绪（可尝试在手机端重启服务或重新切换权限）。"
        />
      )}

      <div className="grid grid-cols-2 gap-2 sm:grid-cols-5">
        <button
          type="button"
          onClick={() => onSelectStatus(undefined)}
          className={`flex cursor-pointer items-center justify-between rounded-lg border bg-[var(--app-header-bg)] px-3 py-2 text-left transition-all hover:border-blue-400 ${
            !selectedStatus
              ? "border-blue-500 ring-1 ring-blue-500/30"
              : "border-black/10 dark:border-white/10"
          }`}
        >
          <span className="text-xs text-black/65 dark:text-white/65">全部状态</span>
          <span className="mono text-lg font-semibold">{statusTotal}</span>
        </button>
        {CAPTURED_STATUS_ORDER.map((statusKey) => {
          const meta = CAPTURED_STATUS_META[statusKey]
          const active = selectedStatus === statusKey
          const count = statusCounts?.[statusKey] ?? 0
          return (
            <button
              key={statusKey}
              type="button"
              onClick={() => onSelectStatus(active ? undefined : statusKey)}
              className={`flex cursor-pointer items-center justify-between rounded-lg border bg-[var(--app-header-bg)] px-3 py-2 text-left transition-all hover:border-blue-400 ${
                active ? meta.activeRing : "border-black/10 dark:border-white/10"
              }`}
            >
              <span className="text-xs text-black/65 dark:text-white/65">{meta.label}</span>
              <span className={`mono text-lg font-semibold ${meta.accent}`}>{count}</span>
            </button>
          )
        })}
      </div>
    </>
  )
}

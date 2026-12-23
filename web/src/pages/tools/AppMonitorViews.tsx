import { Button, Space, Table, Tag, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import type { AppMonitorTargetSnapshot } from "@/core/api/toolsTypes"

function formatSec(sec: number): string {
  if (sec <= 0) return "0s"
  if (sec % 3600 === 0) return `${sec / 3600}h`
  if (sec % 60 === 0) return `${sec / 60}m`
  return `${sec}s`
}

function renderStatus(row: AppMonitorTargetSnapshot) {
  if (!row.enabled) return <Tag className="!m-0">已禁用</Tag>
  if (!row.lastStatus) return <Tag className="!m-0">待巡检</Tag>
  if (row.lastStatus === "healthy") return <Tag color="green" className="!m-0">正常</Tag>
  if (row.lastStatus === "warning") return <Tag color="orange" className="!m-0">告警</Tag>
  return <Tag color="red" className="!m-0">异常/未运行</Tag>
}

export type AppMonitorActionType =
  | "recheck"
  | "test_warning_popup"
  | "test_online_popup"
  | "clear_snooze"

interface AppMonitorListProps {
  targets: AppMonitorTargetSnapshot[]
  isMobile: boolean
  busyKey: string | null
  onAction: (target: AppMonitorTargetSnapshot, action: AppMonitorActionType) => void
}

export function AppMonitorList({ targets, isMobile, busyKey, onAction }: AppMonitorListProps) {
  if (targets.length === 0) return null

  const keyOf = (row: AppMonitorTargetSnapshot) => `${row.inputName}:${row.id}`

  if (isMobile) {
    return (
      <div className="flex flex-col gap-2">
        {targets.map((row) => {
          const busy = busyKey === keyOf(row)
          return (
            <div
              key={keyOf(row)}
              className="rounded-lg border border-black/10 p-2.5 dark:border-white/10"
            >
              <div className="flex items-start justify-between gap-2">
                <div className="min-w-0 flex-1">
                  <Typography.Text strong className="block truncate">
                    {row.name}
                  </Typography.Text>
                  <div className="mono truncate text-xs text-black/55 dark:text-white/55">
                    {row.packageName || row.id} · {row.inputName}
                  </div>
                </div>
                {renderStatus(row)}
              </div>
              <div className="mt-1.5 flex flex-col gap-1 text-xs">
                <div className="text-black/65 dark:text-white/65">
                  巡检 {formatSec(row.checkIntervalSec)} ·{" "}
                  {row.popupEnabled
                    ? `${row.popupMode === "periodic" ? "定期弹窗" : "仅异常弹窗"} / ${formatSec(row.repeatIntervalSec)}`
                    : "弹窗关闭"}
                </div>
                {row.lastResult?.summary && <div>{row.lastResult.summary}</div>}
                {row.snoozeRemainingSec > 0 && (
                  <Tag color="gold" className="!m-0 w-fit">
                    暂缓静音剩余 {formatSec(row.snoozeRemainingSec)}
                  </Tag>
                )}
              </div>
              <div className="mt-2 flex flex-wrap justify-end gap-1">
                <Button size="small" loading={busy} onClick={() => onAction(row, "recheck")}>
                  重检
                </Button>
                <Button size="small" loading={busy} onClick={() => onAction(row, "test_warning_popup")}>
                  测警告
                </Button>
                <Button size="small" loading={busy} onClick={() => onAction(row, "test_online_popup")}>
                  测在线
                </Button>
                {row.snoozeRemainingSec > 0 && (
                  <Button size="small" loading={busy} onClick={() => onAction(row, "clear_snooze")}>
                    解静音
                  </Button>
                )}
              </div>
            </div>
          )
        })}
      </div>
    )
  }

  const columns: ColumnsType<AppMonitorTargetSnapshot> = [
    {
      title: "托管目标",
      width: 200,
      render: (_, row) => (
        <div>
          <Typography.Text strong>{row.name}</Typography.Text>
          <div className="mono text-xs text-black/55 dark:text-white/55">
            {row.packageName || row.id}
          </div>
          <div className="text-[11px] text-black/45 dark:text-white/45">输入源: {row.inputName}</div>
        </div>
      ),
    },
    { title: "状态", width: 100, render: (_, row) => renderStatus(row) },
    {
      title: "巡检与弹窗策略",
      width: 210,
      render: (_, row) => (
        <div className="flex flex-col gap-0.5 text-xs">
          <div>巡检: 每 {formatSec(row.checkIntervalSec)} · 事件: {row.emitEvent}</div>
          <div>
            {row.popupEnabled
              ? `${row.popupMode === "periodic" ? "定期弹窗" : "仅异常弹窗"} · 每 ${formatSec(row.repeatIntervalSec)}`
              : "未启用弹窗"}
          </div>
          {row.snoozeRemainingSec > 0 && (
            <Tag color="gold" className="!m-0 w-fit">
              静音剩余 {formatSec(row.snoozeRemainingSec)}
            </Tag>
          )}
        </div>
      ),
    },
    {
      title: "最近检查结果",
      render: (_, row) => (
        <div className="flex flex-col gap-0.5 text-xs">
          <div>{row.lastResult?.summary || "尚未执行巡检"}</div>
          {row.lastCheckAtMs > 0 && (
            <div className="text-black/50 dark:text-white/50">
              检查于 {new Date(row.lastCheckAtMs).toLocaleTimeString()}
              {row.lastPopupAtMs > 0
                ? ` · 上次弹窗 ${new Date(row.lastPopupAtMs).toLocaleTimeString()} (${row.lastPopupKind ?? "-"})`
                : ""}
            </div>
          )}
        </div>
      ),
    },
    {
      title: "手动测试",
      width: 220,
      render: (_, row) => {
        const busy = busyKey === keyOf(row)
        return (
          <Space size={4} wrap>
            <Button size="small" loading={busy} onClick={() => onAction(row, "recheck")}>
              重检
            </Button>
            <Button size="small" loading={busy} onClick={() => onAction(row, "test_warning_popup")}>
              测警告
            </Button>
            <Button size="small" loading={busy} onClick={() => onAction(row, "test_online_popup")}>
              测在线
            </Button>
            {row.snoozeRemainingSec > 0 && (
              <Button size="small" loading={busy} onClick={() => onAction(row, "clear_snooze")}>
                解静音
              </Button>
            )}
          </Space>
        )
      },
    },
  ]

  return (
    <Table<AppMonitorTargetSnapshot>
      size="small"
      rowKey={(r) => keyOf(r)}
      columns={columns}
      dataSource={targets}
      pagination={false}
      scroll={{ x: 860 }}
    />
  )
}

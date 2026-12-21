import { Button, Card, Divider, InputNumber, Popconfirm, Select, Space, Typography } from "antd"
import { ClockCircleOutlined, DeleteOutlined, PoweroffOutlined } from "@ant-design/icons"
import type { SettingsSnapshot } from "@/core/api/types"
import { SettingSwitchRow } from "./AppRuntimeSettingsCard"

interface LogAndMaintenanceCardProps {
  settings?: SettingsSnapshot
  loading: boolean
  patchingKey?: string
  patchBusy: boolean
  actionBusy: boolean
  runningAction?: string
  extendMinutes: number
  maxLogLinesValue: number | null
  traceMaxValue: number | null
  onExtendMinutesChange: (minutes: number) => void
  onMaxLogLinesFocus: () => void
  onMaxLogLinesChange: (val: number | null) => void
  onMaxLogLinesCommit: () => void
  onTraceMaxFocus: () => void
  onTraceMaxChange: (val: number | null) => void
  onTraceMaxCommit: () => void
  onPatch: (patch: Record<string, unknown>) => void
  onAction: (action: string, extra?: Record<string, unknown>) => void
}

/** 设置页右侧卡片：日志配置、调用链采集、调试 API 续期与清理维护。 */
export function LogAndMaintenanceCard({
  settings: s,
  loading,
  patchingKey,
  patchBusy,
  actionBusy,
  runningAction,
  extendMinutes,
  maxLogLinesValue,
  traceMaxValue,
  onExtendMinutesChange,
  onMaxLogLinesFocus,
  onMaxLogLinesChange,
  onMaxLogLinesCommit,
  onTraceMaxFocus,
  onTraceMaxChange,
  onTraceMaxCommit,
  onPatch,
  onAction,
}: LogAndMaintenanceCardProps) {
  const serverTraceMax = s?.debugTraceMaxRecords ?? 500

  return (
    <Card size="small" title="日志、调试 API 与维护" loading={loading}>
      {s && (
        <div className="flex flex-col gap-3">
          <div className="flex items-center justify-between">
            <Typography.Text>日志等级</Typography.Text>
            <Select
              size="small"
              value={s.logLevel}
              style={{ width: 120 }}
              loading={patchingKey === "logLevel"}
              disabled={patchBusy}
              onChange={(v) => onPatch({ logLevel: v })}
              options={["DEBUG", "INFO", "WARN", "ERROR"].map((l) => ({ label: l, value: l }))}
            />
          </div>
          <SettingSwitchRow
            label="写入文件日志 (logToFile)"
            checked={s.logToFile}
            loading={patchingKey === "logToFile"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ logToFile: v })}
          />
          <SettingSwitchRow
            label="全量输出到 Logcat (logToLogcatAll)"
            checked={s.logToLogcatAll}
            loading={patchingKey === "logToLogcatAll"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ logToLogcatAll: v })}
          />
          <div className="flex items-center justify-between gap-3">
            <Typography.Text className="min-w-0 flex-1">最大日志缓存行数</Typography.Text>
            <InputNumber
              size="small"
              min={100}
              max={20000}
              step={500}
              precision={0}
              disabled={patchBusy}
              value={maxLogLinesValue ?? s.maxLogLines}
              onFocus={onMaxLogLinesFocus}
              onChange={onMaxLogLinesChange}
              onBlur={onMaxLogLinesCommit}
              onPressEnter={onMaxLogLinesCommit}
            />
          </div>

          <SettingSwitchRow
            label="调试期实时调用链采集 (SQLite)"
            checked={s.debugTraceEnabled ?? true}
            loading={patchingKey === "debugTraceEnabled"}
            disabled={patchBusy}
            onChange={(v) => onPatch({ debugTraceEnabled: v })}
          />
          <div className="flex items-center justify-between gap-3">
            <Typography.Text className="min-w-0 flex-1">调用链最大保留条数</Typography.Text>
            <InputNumber
              size="small"
              min={50}
              max={5000}
              step={100}
              precision={0}
              disabled={patchBusy}
              value={traceMaxValue ?? serverTraceMax}
              onFocus={onTraceMaxFocus}
              onChange={onTraceMaxChange}
              onBlur={onTraceMaxCommit}
              onPressEnter={onTraceMaxCommit}
            />
          </div>

          <Divider className="!my-2" />
          <div className="flex flex-wrap items-center justify-between gap-2">
            <Space size="small">
              <Typography.Text>延长调试 API:</Typography.Text>
              <InputNumber
                size="small"
                min={1}
                max={1440}
                precision={0}
                disabled={actionBusy}
                value={extendMinutes}
                onChange={(v) => onExtendMinutesChange(v ?? 60)}
                addonAfter="分钟"
                style={{ width: 130 }}
              />
            </Space>
            <Space size="small">
              <Button
                size="small"
                type="primary"
                icon={<ClockCircleOutlined />}
                disabled={actionBusy}
                loading={runningAction === "extendDebugApi"}
                onClick={() => onAction("extendDebugApi", { minutes: extendMinutes })}
              >
                延长
              </Button>
              <Popconfirm
                title="关闭远程调试 API 后，当前网页将立即断开连接，确认关闭？"
                disabled={actionBusy}
                onConfirm={() => onAction("disableDebugApi")}
              >
                <Button
                  size="small"
                  danger
                  icon={<PoweroffOutlined />}
                  disabled={actionBusy}
                  loading={runningAction === "disableDebugApi"}
                >
                  立即关闭
                </Button>
              </Popconfirm>
            </Space>
          </div>

          <Divider className="!my-2" />
          <Space wrap>
            <Popconfirm
              title="清理内存及持久化文件日志？"
              disabled={actionBusy}
              onConfirm={() => onAction("clearAllLogs")}
            >
              <Button
                size="small"
                icon={<DeleteOutlined />}
                disabled={actionBusy}
                loading={runningAction === "clearAllLogs"}
              >
                清空全部日志
              </Button>
            </Popconfirm>
            <Popconfirm
              title={`清理 ${s.iconCache.count} 个图标缓存 (${(s.iconCache.sizeBytes / 1024).toFixed(1)} KB)？`}
              disabled={actionBusy}
              onConfirm={() => onAction("clearIconCache")}
            >
              <Button
                size="small"
                icon={<DeleteOutlined />}
                disabled={actionBusy}
                loading={runningAction === "clearIconCache"}
              >
                清空图标缓存 ({s.iconCache.count})
              </Button>
            </Popconfirm>
            <Popconfirm
              title={`清理全部 ${s.backupCount} 份历史配置备份？`}
              disabled={actionBusy}
              onConfirm={() => onAction("clearBackups")}
            >
              <Button
                size="small"
                danger
                icon={<DeleteOutlined />}
                disabled={actionBusy}
                loading={runningAction === "clearBackups"}
              >
                清空配置备份 ({s.backupCount})
              </Button>
            </Popconfirm>
          </Space>
        </div>
      )}
    </Card>
  )
}

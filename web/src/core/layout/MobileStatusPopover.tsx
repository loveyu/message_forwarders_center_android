import { ClockCircleOutlined } from "@ant-design/icons"
import { Badge, Button, Popover, Tag } from "antd"
import type { DebugApiConnectionHint } from "@/core/api/client"
import type { DebugStatusData } from "@/core/api/types"

interface MobileStatusPopoverProps {
  status?: DebugStatusData
  isError: boolean
  errorHint: DebugApiConnectionHint | null
  formattedRemain: string
  extending: boolean
  onExtend: () => void
}

/** 移动端顶栏运行状态与版本详情弹层。 */
export function MobileStatusPopover({
  status,
  isError,
  errorHint,
  formattedRemain,
  extending,
  onExtend,
}: MobileStatusPopoverProps) {
  const serviceRunning = status?.service.running

  return (
    <Popover
      trigger="click"
      placement="bottom"
      content={
        <div className="w-56 flex flex-col gap-2 text-xs">
          <div className="flex items-center justify-between gap-2">
            <span className="opacity-65">设备状态</span>
            {isError ? (
              <Tag color={errorHint?.tagColor ?? "error"} className="!m-0">
                {errorHint?.tagText ?? "设备连接异常"}
              </Tag>
            ) : (
              <Tag color={serviceRunning ? "success" : "default"} className="!m-0">
                {serviceRunning ? "转发运行中" : "服务已停止"}
              </Tag>
            )}
          </div>
          {status && (
            <>
              <div className="flex items-center justify-between gap-2">
                <span className="opacity-65">版本</span>
                <span className="mono truncate">v{status.app.versionName}</span>
              </div>
              <div className="flex items-center justify-between gap-2">
                <span className="opacity-65">分支</span>
                <span className="mono">{status.app.gitBranch}</span>
              </div>
              <div className="flex items-center justify-between gap-2">
                <span className="opacity-65">调试剩余</span>
                <span className="mono">{formattedRemain}</span>
              </div>
              <Button
                size="small"
                type="primary"
                block
                icon={<ClockCircleOutlined />}
                loading={extending}
                onClick={onExtend}
              >
                延长调试 API (+1h)
              </Button>
            </>
          )}
        </div>
      }
    >
      <Button
        type="text"
        size="small"
        aria-label="查看运行状态与版本"
        className="!inline-flex !h-8 !items-center !px-2"
      >
        <Badge
          status={
            isError
              ? errorHint?.tagColor === "warning"
                ? "warning"
                : "error"
              : serviceRunning
                ? "success"
                : "default"
          }
        />
      </Button>
    </Popover>
  )
}

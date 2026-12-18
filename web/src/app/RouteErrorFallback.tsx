import { useRouteError } from "react-router"
import { Button, Result, Space } from "antd"

function isChunkLoadError(err: unknown): boolean {
  const msg = err instanceof Error ? err.message : String(err ?? "")
  return (
    msg.includes("Failed to fetch dynamically imported module") ||
    msg.includes("Importing a module script failed") ||
    msg.includes("ChunkLoadError") ||
    msg.includes("Loading chunk")
  )
}

/** 路由级错误边界：兜底 APK 升级后旧页面懒加载 chunk 404 及页面渲染异常。 */
export function RouteErrorFallback() {
  const error = useRouteError()
  const chunkError = isChunkLoadError(error)
  const detail = error instanceof Error ? error.message : String(error ?? "未知页面错误")

  return (
    <div className="flex min-h-[320px] items-center justify-center p-4">
      <Result
        status="warning"
        title={chunkError ? "页面资源已更新" : "页面加载异常"}
        subTitle={
          chunkError
            ? "手机端应用可能刚升级或重启，当前页面缓存的脚本已失效，刷新即可恢复。"
            : detail
        }
        extra={
          <Space>
            <Button type="primary" onClick={() => window.location.reload()}>
              刷新页面
            </Button>
            <Button
              onClick={() => {
                window.location.href = "/"
              }}
            >
              返回概览
            </Button>
          </Space>
        }
      />
    </div>
  )
}

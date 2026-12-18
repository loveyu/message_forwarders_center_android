import { useEffect, useMemo } from "react"
import { RouterProvider } from "react-router"
import { App as AntdApp, ConfigProvider } from "antd"
import zhCN from "antd/locale/zh_CN"
import { StyleProvider } from "@ant-design/cssinjs"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { DebugApiError } from "@/core/api/client"
import { useAppStore } from "@/core/store/app"
import { buildAntdTheme } from "@/core/theme/antd"
import { router } from "./router"

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 2_000,
      refetchOnWindowFocus: false,
      retry: (failureCount, error) => {
        if (error instanceof DOMException && error.name === "AbortError") return false
        if (error instanceof DebugApiError) {
          // 确定性 4xx 与代理确诊的未开启/过期错误不重试，避免无效往返与错误延迟
          if (error.status >= 400 && error.status < 500) return false
          const code = error.details?.code
          if (code === "ADB_DEBUG_API_DISABLED" || code === "ADB_DEBUG_API_EXPIRED") return false
        }
        return failureCount < 1
      },
    },
  },
})

export function App() {
  const resolvedTheme = useAppStore((s) => s.resolvedTheme)
  const syncSystemTheme = useAppStore((s) => s.syncSystemTheme)

  useEffect(() => {
    const mq = window.matchMedia("(prefers-color-scheme: dark)")
    const listener = () => syncSystemTheme()
    mq.addEventListener("change", listener)
    return () => mq.removeEventListener("change", listener)
  }, [syncSystemTheme])

  const themeConfig = useMemo(() => buildAntdTheme(resolvedTheme), [resolvedTheme])

  return (
    <StyleProvider layer>
      <ConfigProvider locale={zhCN} theme={themeConfig}>
        <AntdApp>
          <QueryClientProvider client={queryClient}>
            <RouterProvider router={router} />
          </QueryClientProvider>
        </AntdApp>
      </ConfigProvider>
    </StyleProvider>
  )
}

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
        // 401 属于认证失效，绝不自动重试以免在设备端产生未授权请求风暴
        if (error instanceof DebugApiError && error.status === 401) return false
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

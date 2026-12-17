import { useEffect, useMemo, useRef, useState } from "react"
import { Outlet, useLocation, useNavigate } from "react-router"
import {
  ClockCircleOutlined,
  KeyOutlined,
  MenuFoldOutlined,
  MenuOutlined,
  MenuUnfoldOutlined,
  MoonOutlined,
  SunOutlined,
} from "@ant-design/icons"
import { App as AntdApp, Button, Layout, Space, Tag, Tooltip, Typography } from "antd"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { getDebugApiConnectionHint } from "@/core/api/client"
import { debugApi } from "@/core/api/endpoints"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore, type ThemePreference } from "@/core/store/app"
import { AdminNav } from "./AdminNav"
import { MobileStatusPopover } from "./MobileStatusPopover"
import { TokenModal } from "./TokenModal"

const { Header, Content } = Layout

const NAV_TITLES: Record<string, string> = {
  "/": "概览",
  "/components": "组件状态",
  "/plugins": "插件状态",
  "/notifications": "通知数据",
  "/traces": "调用链",
  "/logs": "日志与文件",
  "/config": "配置与备份",
  "/rule-lab": "规则调试台",
  "/screenshot": "实时截图",
  "/settings": "系统设置",
}

const AUTO_EXTEND_THRESHOLD_SEC = 10 * 60
const AUTO_EXTEND_MINUTES = 60
const AUTO_EXTEND_CHECK_INTERVAL_MS = 60_000

function formatRemain(sec: number): string {
  const safe = Math.max(0, Math.floor(sec))
  const m = Math.floor(safe / 60)
  const s = safe % 60
  return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`
}

export function AdminLayout() {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const location = useLocation()
  const queryClient = useQueryClient()
  const isMobile = useIsMobile()
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false)

  const token = useAppStore((s) => s.token)
  const authPromptOpen = useAppStore((s) => s.authPromptOpen)
  const themePref = useAppStore((s) => s.theme)
  const resolvedTheme = useAppStore((s) => s.resolvedTheme)
  const collapsed = useAppStore((s) => s.sidebarCollapsed)
  const toggleSidebar = useAppStore((s) => s.toggleSidebar)
  const setTheme = useAppStore((s) => s.setTheme)
  const setAuthPromptOpen = useAppStore((s) => s.setAuthPromptOpen)

  const statusQuery = useQuery({
    queryKey: ["status"],
    queryFn: () => debugApi.getStatus(),
    enabled: Boolean(token) && !authPromptOpen,
    refetchInterval: 5_000,
    retry: false,
  })

  const [nowMs, setNowMs] = useState(() => Date.now())
  useEffect(() => {
    const timer = window.setInterval(() => setNowMs(Date.now()), 1_000)
    return () => window.clearInterval(timer)
  }, [])

  const remainingSec = useMemo(() => {
    const serverSec = statusQuery.data?.debugApi.remainingSec
    if (serverSec == null) return 0
    const elapsedSec = Math.max(0, Math.floor((nowMs - statusQuery.dataUpdatedAt) / 1000))
    return Math.max(0, serverSec - elapsedSec)
  }, [statusQuery.data, statusQuery.dataUpdatedAt, nowMs])

  const extendMutation = useMutation({
    mutationFn: ({ minutes }: { minutes: number; auto?: boolean }) =>
      debugApi.runAction("extendDebugApi", { minutes }),
    onSuccess: (_, vars) => {
      if (vars.auto) {
        message.info(`远程调试 API 剩余不足 10 分钟，已自动续期 ${vars.minutes} 分钟`)
      } else {
        message.success(`已延长远程调试 API ${vars.minutes} 分钟`)
      }
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["settings"] })
    },
    onError: (err, vars) => {
      if (!vars.auto) {
        message.error(err instanceof Error ? err.message : "延长失败")
      }
    },
  })

  const autoExtendBusyRef = useRef(false)
  const { mutateAsync: runExtendAsync } = extendMutation

  useEffect(() => {
    if (!token || authPromptOpen) return
    let cancelled = false

    const checkAndAutoExtend = async () => {
      if (cancelled || autoExtendBusyRef.current) return
      autoExtendBusyRef.current = true
      try {
        const status = await debugApi.getStatus()
        if (cancelled) return
        const remain = status.debugApi.remainingSec
        if (remain > 0 && remain <= AUTO_EXTEND_THRESHOLD_SEC) {
          await runExtendAsync({ minutes: AUTO_EXTEND_MINUTES, auto: true })
        }
      } catch {
        // 静默忽略，等待下次每分钟巡检
      } finally {
        autoExtendBusyRef.current = false
      }
    }

    void checkAndAutoExtend()
    const timer = window.setInterval(() => {
      void checkAndAutoExtend()
    }, AUTO_EXTEND_CHECK_INTERVAL_MS)

    return () => {
      cancelled = true
      window.clearInterval(timer)
    }
  }, [token, authPromptOpen, runExtendAsync])

  const cycleTheme = () => {
    const order: ThemePreference[] = ["auto", "light", "dark"]
    const next = order[(order.indexOf(themePref) + 1) % order.length]
    setTheme(next)
  }

  const themeLabel = themePref === "auto" ? "跟随系统" : themePref === "dark" ? "暗色" : "亮色"
  const serviceRunning = statusQuery.data?.service.running
  const statusErrorHint = statusQuery.isError ? getDebugApiConnectionHint(statusQuery.error) : null
  const selectedNavKey = location.pathname === "" ? "/" : location.pathname
  const currentNavLabel = NAV_TITLES[selectedNavKey] ?? "FlowGate"
  const formattedRemain = formatRemain(remainingSec)

  const handleMenuSelect = (key: string) => {
    navigate(key)
    if (isMobile) setMobileMenuOpen(false)
  }

  return (
    <Layout className="min-h-screen">
      <AdminNav
        isMobile={isMobile}
        collapsed={collapsed}
        mobileMenuOpen={mobileMenuOpen}
        selectedKey={selectedNavKey}
        status={statusQuery.data}
        onCloseMobile={() => setMobileMenuOpen(false)}
        onSelect={handleMenuSelect}
      />

      <Layout className="min-w-0">
        <Header className="flex !h-14 items-center justify-between gap-2 border-b border-black/10 !px-2.5 !leading-normal sm:!px-4 dark:border-white/10">
          <div className="flex min-w-0 items-center gap-1.5 sm:gap-2">
            <Button
              type="text"
              className="shrink-0"
              aria-label={isMobile ? "打开导航菜单" : "折叠侧边栏"}
              icon={
                isMobile ? (
                  <MenuOutlined />
                ) : collapsed ? (
                  <MenuUnfoldOutlined />
                ) : (
                  <MenuFoldOutlined />
                )
              }
              onClick={() => (isMobile ? setMobileMenuOpen(true) : toggleSidebar())}
            />
            {isMobile && (
              <Typography.Text strong className="truncate text-sm">
                {currentNavLabel}
              </Typography.Text>
            )}
            {!isMobile && statusQuery.data && (
              <Space size={6}>
                <Tag color={serviceRunning ? "success" : "default"} className="!m-0">
                  {serviceRunning ? "转发运行中" : "服务已停止"}
                </Tag>
                <Typography.Text type="secondary" className="text-xs">
                  v{statusQuery.data.app.versionName} ({statusQuery.data.app.gitBranch})
                </Typography.Text>
              </Space>
            )}
            {!isMobile && statusQuery.isError && token && (
              <Tag color={statusErrorHint?.tagColor ?? "error"} className="!m-0 shrink-0">
                {statusErrorHint?.tagText ?? "设备连接异常"}
              </Tag>
            )}
          </div>

          <div className="flex shrink-0 items-center gap-1 sm:gap-1.5">
            {isMobile && (statusQuery.data || (statusQuery.isError && token)) && (
              <MobileStatusPopover
                status={statusQuery.data}
                isError={statusQuery.isError}
                errorHint={statusErrorHint}
                formattedRemain={formattedRemain}
                extending={extendMutation.isPending}
                onExtend={() => extendMutation.mutate({ minutes: AUTO_EXTEND_MINUTES })}
              />
            )}
            {statusQuery.data && (
              <Tooltip title="剩余不足 10 分钟时自动续期，也可点击手动延长 60 分钟">
                <Button
                  size="small"
                  icon={<ClockCircleOutlined />}
                  loading={extendMutation.isPending}
                  onClick={() => extendMutation.mutate({ minutes: AUTO_EXTEND_MINUTES })}
                >
                  {isMobile ? formattedRemain : `剩余 ${formattedRemain} (+1h)`}
                </Button>
              </Tooltip>
            )}
            <Tooltip title={`切换主题（当前：${themeLabel}）`}>
              <Button
                type="text"
                aria-label={`切换主题（当前：${themeLabel}）`}
                icon={resolvedTheme === "dark" ? <MoonOutlined /> : <SunOutlined />}
                onClick={cycleTheme}
              />
            </Tooltip>
            <Tooltip title="配置调试 Token">
              <Button
                type="text"
                aria-label="配置调试 Token"
                icon={<KeyOutlined />}
                onClick={() => setAuthPromptOpen(true)}
              />
            </Tooltip>
          </div>
        </Header>

        <Content className="min-w-0 overflow-x-hidden overflow-y-auto p-2.5 sm:p-4">
          <Outlet />
        </Content>
      </Layout>

      <TokenModal />
    </Layout>
  )
}

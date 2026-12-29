import { useEffect, useRef, useState } from "react"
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
import { getDebugApiConnectionHint, type DebugApiConnectionHint } from "@/core/api/client"
import { debugApi } from "@/core/api/endpoints"
import type { DebugStatusData } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore, type ThemePreference } from "@/core/store/app"
import { AdminNav } from "./AdminNav"
import { MobileStatusPopover } from "./MobileStatusPopover"
import { TokenModal } from "./TokenModal"

const { Header, Content } = Layout

const NAV_TITLES: Record<string, string> = {
  "/": "概览",
  "/components": "组件状态",
  "/m2m-proxies": "M2M 代理",
  "/syncthing": "Syncthing",
  "/plugins": "插件状态",
  "/scripts": "动态脚本",
  "/notifications": "通知数据",
  "/traces": "调用链",
  "/logs": "日志与文件",
  "/files": "文件管理",
  "/config": "配置与备份",
  "/rule-lab": "规则调试台",
  "/tools": "实用工具",
  "/terminal": "终端",
  "/screenshot": "实时截图",
  "/settings": "系统设置",
}

const AUTO_EXTEND_THRESHOLD_SEC = 10 * 60
const AUTO_EXTEND_MINUTES = 60
const AUTO_EXTEND_MAX_IDLE_MS = 30 * 60 * 1000

function formatRemain(sec: number): string {
  const safe = Math.max(0, Math.floor(sec))
  const m = Math.floor(safe / 60)
  const s = safe % 60
  return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`
}

/**
 * 隔离 1 秒倒计时刷新状态，避免顶栏每秒触发 AdminLayout 与子路由页面整树重渲染。
 */
function DebugApiCountdownControls({
  isMobile,
  status,
  dataUpdatedAt,
  isError,
  hasToken,
  errorHint,
  extending,
  onExtend,
}: {
  isMobile: boolean
  status?: DebugStatusData
  dataUpdatedAt: number
  isError: boolean
  hasToken: boolean
  errorHint: DebugApiConnectionHint | null
  extending: boolean
  onExtend: () => void
}) {
  const [nowMs, setNowMs] = useState(() => Date.now())
  useEffect(() => {
    const timer = window.setInterval(() => setNowMs(Date.now()), 1_000)
    return () => window.clearInterval(timer)
  }, [])

  const serverSec = status?.debugApi.remainingSec
  const remainingSec =
    serverSec == null
      ? 0
      : Math.max(0, serverSec - Math.max(0, Math.floor((nowMs - dataUpdatedAt) / 1000)))
  const formattedRemain = formatRemain(remainingSec)

  return (
    <>
      {isMobile && (status || (isError && hasToken)) && (
        <MobileStatusPopover
          status={status}
          isError={isError}
          errorHint={errorHint}
          formattedRemain={formattedRemain}
          extending={extending}
          onExtend={onExtend}
        />
      )}
      {status && (
        <Tooltip title="页面活跃且剩余不足 10 分钟时自动续期，也可点击手动延长 60 分钟">
          <Button
            size="small"
            className="tabular-nums"
            icon={<ClockCircleOutlined />}
            loading={extending}
            onClick={onExtend}
          >
            {isMobile ? formattedRemain : `剩余 ${formattedRemain} (+1h)`}
          </Button>
        </Tooltip>
      )}
    </>
  )
}

export function AdminLayout() {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const location = useLocation()
  const queryClient = useQueryClient()
  const isMobile = useIsMobile()
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false)

  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const themePref = useAppStore((s) => s.theme)
  const resolvedTheme = useAppStore((s) => s.resolvedTheme)
  const collapsed = useAppStore((s) => s.sidebarCollapsed)
  const toggleSidebar = useAppStore((s) => s.toggleSidebar)
  const setTheme = useAppStore((s) => s.setTheme)
  const setAuthPromptOpen = useAppStore((s) => s.setAuthPromptOpen)

  const statusQuery = useQuery({
    queryKey: ["status"],
    queryFn: ({ signal }) => debugApi.getStatus(undefined, { signal }),
    enabled: Boolean(token) && !authRequired,
    refetchInterval: 5_000,
    retry: false,
  })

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
  const lastActivityMsRef = useRef<number>(Date.now())
  const { mutateAsync: runExtendAsync } = extendMutation

  useEffect(() => {
    const markActive = () => {
      lastActivityMsRef.current = Date.now()
    }
    window.addEventListener("pointerdown", markActive, { passive: true })
    window.addEventListener("keydown", markActive, { passive: true })
    return () => {
      window.removeEventListener("pointerdown", markActive)
      window.removeEventListener("keydown", markActive)
    }
  }, [])

  // 复用 statusQuery 的轮询结果触发自动续期；页面隐藏或长时间无操作时暂停续期，保留 1 小时自动关闭安全边界
  const serverRemainingSec = statusQuery.data?.debugApi.remainingSec
  useEffect(() => {
    if (!token || authRequired || serverRemainingSec == null) return
    if (document.hidden || Date.now() - lastActivityMsRef.current > AUTO_EXTEND_MAX_IDLE_MS) return
    if (serverRemainingSec <= 0 || serverRemainingSec > AUTO_EXTEND_THRESHOLD_SEC) return
    if (autoExtendBusyRef.current) return

    autoExtendBusyRef.current = true
    void runExtendAsync({ minutes: AUTO_EXTEND_MINUTES, auto: true })
      .catch(() => {
        // 静默忽略，等待下次状态轮询重试
      })
      .finally(() => {
        autoExtendBusyRef.current = false
      })
  }, [token, authRequired, serverRemainingSec, runExtendAsync])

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

  const handleMenuSelect = (key: string) => {
    navigate(key)
    if (isMobile) setMobileMenuOpen(false)
  }

  return (
    <Layout className="h-dvh overflow-hidden">
      <AdminNav
        isMobile={isMobile}
        collapsed={collapsed}
        mobileMenuOpen={mobileMenuOpen}
        selectedKey={selectedNavKey}
        status={statusQuery.data}
        onCloseMobile={() => setMobileMenuOpen(false)}
        onSelect={handleMenuSelect}
      />

      <Layout className="min-h-0 min-w-0">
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
            <DebugApiCountdownControls
              isMobile={isMobile}
              status={statusQuery.data}
              dataUpdatedAt={statusQuery.dataUpdatedAt}
              isError={statusQuery.isError}
              hasToken={Boolean(token)}
              errorHint={statusErrorHint}
              extending={extendMutation.isPending}
              onExtend={() => extendMutation.mutate({ minutes: AUTO_EXTEND_MINUTES })}
            />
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

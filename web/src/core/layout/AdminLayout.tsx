import { useEffect, useMemo, useRef, useState } from "react"
import { Outlet, useLocation, useNavigate } from "react-router"
import {
  ApiOutlined,
  AppstoreOutlined,
  BellOutlined,
  BugOutlined,
  ClockCircleOutlined,
  DashboardOutlined,
  FileTextOutlined,
  KeyOutlined,
  MenuFoldOutlined,
  MenuUnfoldOutlined,
  MoonOutlined,
  NodeIndexOutlined,
  SettingOutlined,
  SunOutlined,
  UnorderedListOutlined,
} from "@ant-design/icons"
import { App as AntdApp, Button, Layout, Menu, Space, Tag, Tooltip, Typography } from "antd"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import { useAppStore, type ThemePreference } from "@/core/store/app"
import { TokenModal } from "./TokenModal"

const { Sider, Header, Content } = Layout

const NAV_ITEMS = [
  { key: "/", icon: <DashboardOutlined />, label: "概览" },
  { key: "/components", icon: <AppstoreOutlined />, label: "组件状态" },
  { key: "/plugins", icon: <ApiOutlined />, label: "插件状态" },
  { key: "/notifications", icon: <BellOutlined />, label: "通知数据" },
  { key: "/traces", icon: <NodeIndexOutlined />, label: "调用链" },
  { key: "/logs", icon: <UnorderedListOutlined />, label: "日志与文件" },
  { key: "/config", icon: <FileTextOutlined />, label: "配置与备份" },
  { key: "/rule-lab", icon: <BugOutlined />, label: "规则调试台" },
  { key: "/settings", icon: <SettingOutlined />, label: "设置与截图" },
]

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

  const token = useAppStore((s) => s.token)
  const themePref = useAppStore((s) => s.theme)
  const resolvedTheme = useAppStore((s) => s.resolvedTheme)
  const collapsed = useAppStore((s) => s.sidebarCollapsed)
  const toggleSidebar = useAppStore((s) => s.toggleSidebar)
  const setTheme = useAppStore((s) => s.setTheme)
  const setAuthPromptOpen = useAppStore((s) => s.setAuthPromptOpen)

  const statusQuery = useQuery({
    queryKey: ["status"],
    queryFn: () => debugApi.getStatus(),
    enabled: Boolean(token),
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
    if (!token) return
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
  }, [token, runExtendAsync])

  const cycleTheme = () => {
    const order: ThemePreference[] = ["auto", "light", "dark"]
    const next = order[(order.indexOf(themePref) + 1) % order.length]
    setTheme(next)
  }

  const themeLabel = themePref === "auto" ? "跟随系统" : themePref === "dark" ? "暗色" : "亮色"
  const serviceRunning = statusQuery.data?.service.running

  return (
    <Layout className="min-h-screen">
      <Sider
        collapsible
        collapsed={collapsed}
        trigger={null}
        width={200}
        className="border-r border-black/10 dark:border-white/10"
      >
        <div className="flex h-14 items-center justify-center gap-2 border-b border-black/10 px-3 dark:border-white/10">
          <img src="/favicon.svg" alt="FlowGate" className="h-6 w-6 shrink-0" />
          {!collapsed && (
            <Typography.Text strong className="truncate text-base">
              FlowGate
            </Typography.Text>
          )}
        </div>
        <Menu
          mode="inline"
          selectedKeys={[location.pathname === "" ? "/" : location.pathname]}
          items={NAV_ITEMS}
          onClick={({ key }) => navigate(key)}
          className="!border-e-0"
        />
      </Sider>

      <Layout>
        <Header className="flex h-14 items-center justify-between border-b border-black/10 dark:border-white/10">
          <Space size="small">
            <Button
              type="text"
              icon={collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
              onClick={toggleSidebar}
            />
            {statusQuery.data && (
              <Space size={6} className="hidden sm:inline-flex">
                <Tag color={serviceRunning ? "success" : "default"}>
                  {serviceRunning ? "转发运行中" : "服务已停止"}
                </Tag>
                <Typography.Text type="secondary" className="text-xs">
                  v{statusQuery.data.app.versionName} ({statusQuery.data.app.gitBranch})
                </Typography.Text>
              </Space>
            )}
            {statusQuery.isError && token && <Tag color="error">设备连接异常</Tag>}
          </Space>

          <Space size="small">
            {statusQuery.data && (
              <Tooltip title="剩余不足 10 分钟时自动续期，也可点击手动延长 60 分钟">
                <Button
                  size="small"
                  icon={<ClockCircleOutlined />}
                  loading={extendMutation.isPending}
                  onClick={() => extendMutation.mutate({ minutes: AUTO_EXTEND_MINUTES })}
                >
                  剩余 {formatRemain(remainingSec)} (+1h)
                </Button>
              </Tooltip>
            )}
            <Tooltip title={`切换主题（当前：${themeLabel}）`}>
              <Button
                type="text"
                icon={resolvedTheme === "dark" ? <MoonOutlined /> : <SunOutlined />}
                onClick={cycleTheme}
              />
            </Tooltip>
            <Tooltip title="配置调试 Token">
              <Button
                type="text"
                icon={<KeyOutlined />}
                onClick={() => setAuthPromptOpen(true)}
              />
            </Tooltip>
          </Space>
        </Header>

        <Content className="overflow-auto p-4">
          <Outlet />
        </Content>
      </Layout>

      <TokenModal />
    </Layout>
  )
}

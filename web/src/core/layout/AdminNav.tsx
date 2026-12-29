import { Drawer, Layout, Menu, Tag, Typography } from "antd"
import {
  ApiOutlined,
  AppstoreOutlined,
  BellOutlined,
  BugOutlined,
  CameraOutlined,
  CodeOutlined,
  ConsoleSqlOutlined,
  DashboardOutlined,
  FileTextOutlined,
  FolderOpenOutlined,
  GlobalOutlined,
  NodeIndexOutlined,
  SettingOutlined,
  SyncOutlined,
  ToolOutlined,
  UnorderedListOutlined,
} from "@ant-design/icons"
import type { DebugStatusData } from "@/core/api/types"

const { Sider } = Layout

const NAV_ITEMS = [
  { key: "/", icon: <DashboardOutlined />, label: "概览" },
  { key: "/components", icon: <AppstoreOutlined />, label: "组件状态" },
  { key: "/m2m-proxies", icon: <GlobalOutlined />, label: "M2M 代理" },
  { key: "/syncthing", icon: <SyncOutlined />, label: "Syncthing" },
  { key: "/plugins", icon: <ApiOutlined />, label: "插件状态" },
  { key: "/scripts", icon: <CodeOutlined />, label: "动态脚本" },
  { key: "/notifications", icon: <BellOutlined />, label: "通知数据" },
  { key: "/traces", icon: <NodeIndexOutlined />, label: "调用链" },
  { key: "/logs", icon: <UnorderedListOutlined />, label: "日志与文件" },
  { key: "/files", icon: <FolderOpenOutlined />, label: "文件管理" },
  { key: "/config", icon: <FileTextOutlined />, label: "配置与备份" },
  { key: "/rule-lab", icon: <BugOutlined />, label: "规则调试台" },
  { key: "/tools", icon: <ToolOutlined />, label: "实用工具" },
  { key: "/terminal", icon: <ConsoleSqlOutlined />, label: "终端" },
  { key: "/screenshot", icon: <CameraOutlined />, label: "实时截图" },
  { key: "/settings", icon: <SettingOutlined />, label: "系统设置" },
]

interface AdminNavProps {
  isMobile: boolean
  collapsed: boolean
  mobileMenuOpen: boolean
  selectedKey: string
  status?: DebugStatusData
  onCloseMobile: () => void
  onSelect: (key: string) => void
}

/** 控制台导航栏：桌面端为可折叠侧边栏，移动端为抽屉菜单。 */
export function AdminNav({
  isMobile,
  collapsed,
  mobileMenuOpen,
  selectedKey,
  status,
  onCloseMobile,
  onSelect,
}: AdminNavProps) {
  const serviceRunning = status?.service.running

  if (!isMobile) {
    return (
      <Sider
        collapsible
        collapsed={collapsed}
        trigger={null}
        width={200}
        className="h-full overflow-y-auto border-r border-black/10 dark:border-white/10"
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
          selectedKeys={[selectedKey]}
          items={NAV_ITEMS}
          onClick={({ key }) => onSelect(key)}
          className="!border-e-0"
        />
      </Sider>
    )
  }

  return (
    <Drawer
      placement="left"
      open={mobileMenuOpen}
      onClose={onCloseMobile}
      size={240}
      closable={false}
      styles={{ body: { padding: 0 } }}
    >
      <div className="flex h-14 items-center gap-2 border-b border-black/10 px-4 dark:border-white/10">
        <img src="/favicon.svg" alt="FlowGate" className="h-6 w-6 shrink-0" />
        <Typography.Text strong className="truncate text-base">
          FlowGate
        </Typography.Text>
        {status && (
          <Tag color={serviceRunning ? "success" : "default"} className="!m-0 ml-auto">
            {serviceRunning ? "运行中" : "已停止"}
          </Tag>
        )}
      </div>
      <Menu
        mode="inline"
        selectedKeys={[selectedKey]}
        items={NAV_ITEMS}
        onClick={({ key }) => onSelect(key)}
        className="!border-e-0"
      />
      {status && (
        <div className="border-t border-black/10 px-4 py-3 text-xs text-black/50 dark:border-white/10 dark:text-white/50">
          v{status.app.versionName} ({status.app.gitBranch})
        </div>
      )}
    </Drawer>
  )
}

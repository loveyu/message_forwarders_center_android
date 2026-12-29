import { lazy, Suspense } from "react"
import { createBrowserRouter, Navigate } from "react-router"
import { Spin } from "antd"
import { AdminLayout } from "@/core/layout/AdminLayout"
import { RouteErrorFallback } from "./RouteErrorFallback"

const DashboardPage = lazy(() => import("@/pages/DashboardPage"))
const ComponentsPage = lazy(() => import("@/pages/ComponentsPage"))
const M2mProxiesPage = lazy(() => import("@/pages/M2mProxiesPage"))
const SyncthingPage = lazy(() => import("@/pages/SyncthingPage"))
const PluginsPage = lazy(() => import("@/pages/PluginsPage"))
const ScriptsPage = lazy(() => import("@/pages/ScriptsPage"))
const NotificationsPage = lazy(() => import("@/pages/NotificationsPage"))
const TracesPage = lazy(() => import("@/pages/TracesPage"))
const LogsPage = lazy(() => import("@/pages/LogsPage"))
const FilesPage = lazy(() => import("@/pages/FilesPage"))
const ConfigPage = lazy(() => import("@/pages/ConfigPage"))
const RuleLabPage = lazy(() => import("@/pages/RuleLabPage"))
const ToolsPage = lazy(() => import("@/pages/ToolsPage"))
const TerminalPage = lazy(() => import("@/pages/TerminalPage"))
const ScreenshotPage = lazy(() => import("@/pages/ScreenshotPage"))
const SettingsPage = lazy(() => import("@/pages/SettingsPage"))

function wrapLazy(node: React.ReactNode) {
  return (
    <Suspense
      fallback={
        <div className="flex h-64 items-center justify-center">
          <Spin size="large" />
        </div>
      }
    >
      {node}
    </Suspense>
  )
}

export const router = createBrowserRouter([
  {
    path: "/",
    element: <AdminLayout />,
    errorElement: <RouteErrorFallback />,
    children: [
      {
        errorElement: <RouteErrorFallback />,
        children: [
          { index: true, element: wrapLazy(<DashboardPage />) },
          { path: "components", element: wrapLazy(<ComponentsPage />) },
          { path: "m2m-proxies", element: wrapLazy(<M2mProxiesPage />) },
          { path: "syncthing", element: wrapLazy(<SyncthingPage />) },
          { path: "plugins", element: wrapLazy(<PluginsPage />) },
          { path: "scripts", element: wrapLazy(<ScriptsPage />) },
          { path: "notifications", element: wrapLazy(<NotificationsPage />) },
          { path: "traces", element: wrapLazy(<TracesPage />) },
          { path: "logs", element: wrapLazy(<LogsPage />) },
          { path: "files", element: wrapLazy(<FilesPage />) },
          { path: "config", element: wrapLazy(<ConfigPage />) },
          { path: "rule-lab", element: wrapLazy(<RuleLabPage />) },
          { path: "tools", element: wrapLazy(<ToolsPage />) },
          { path: "terminal", element: wrapLazy(<TerminalPage />) },
          { path: "screenshot", element: wrapLazy(<ScreenshotPage />) },
          { path: "settings", element: wrapLazy(<SettingsPage />) },
          { path: "*", element: <Navigate to="/" replace /> },
        ],
      },
    ],
  },
])

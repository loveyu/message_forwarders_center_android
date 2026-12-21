import { useCallback, useEffect, useState } from "react"
import { useSearchParams } from "react-router"
import { Alert, Button, Space, Tabs } from "antd"
import {
  FileTextOutlined,
  PauseCircleOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
} from "@ant-design/icons"
import { debugApi } from "@/core/api/endpoints"
import type {
  M2mConnectionsData,
  M2mProvidersData,
  M2mProxiesData,
} from "@/core/api/m2mRuntimeTypes"
import { M2mCandidateYamlModal } from "./m2m/M2mCandidateYamlModal"
import { M2mConnectionsTab } from "./m2m/M2mConnectionsTab"
import { M2mDnsTab } from "./m2m/M2mDnsTab"
import { M2mProvidersTab } from "./m2m/M2mProvidersTab"
import { M2mProxiesTab } from "./m2m/M2mProxiesTab"

type TabKey = "proxies" | "providers" | "connections" | "dns"
const VALID_TABS = new Set<TabKey>(["proxies", "providers", "connections", "dns"])

/** M2M 运行时代理、Provider 节点明细与活跃连接页面。 */
export default function M2mProxiesPage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const rawTab = searchParams.get("tab") as TabKey | null
  const activeTab: TabKey = rawTab && VALID_TABS.has(rawTab) ? rawTab : "proxies"
  const yamlOpen = searchParams.get("yaml") === "1"

  const [error, setError] = useState<string | null>(null)
  const [polling, setPolling] = useState(true)

  const setActiveTab = useCallback(
    (next: TabKey) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          if (next === "proxies") params.delete("tab")
          else params.set("tab", next)
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  const setYamlOpen = useCallback(
    (open: boolean) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          if (open) params.set("yaml", "1")
          else params.delete("yaml")
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  const [proxies, setProxies] = useState<M2mProxiesData | null>(null)
  const [proxiesLoading, setProxiesLoading] = useState(false)

  const [providers, setProviders] = useState<M2mProvidersData | null>(null)
  const [providersLoading, setProvidersLoading] = useState(false)

  const [connections, setConnections] = useState<M2mConnectionsData | null>(null)
  const [connectionsLoading, setConnectionsLoading] = useState(false)

  const loadProxies = useCallback(async () => {
    setProxiesLoading(true)
    setError(null)
    try {
      setProxies(await debugApi.getM2mProxies())
    } catch (err) {
      setError(err instanceof Error ? err.message : "读取策略组失败")
    } finally {
      setProxiesLoading(false)
    }
  }, [])

  const loadProviders = useCallback(async () => {
    setProvidersLoading(true)
    setError(null)
    try {
      setProviders(await debugApi.getM2mProviders())
    } catch (err) {
      setError(err instanceof Error ? err.message : "读取 Provider 失败")
    } finally {
      setProvidersLoading(false)
    }
  }, [])

  const loadConnections = useCallback(async (showLoading = false) => {
    if (showLoading) setConnectionsLoading(true)
    try {
      setConnections(await debugApi.getM2mConnections())
      setError(null)
    } catch (err) {
      setError(err instanceof Error ? err.message : "读取连接列表失败")
    } finally {
      if (showLoading) setConnectionsLoading(false)
    }
  }, [])

  useEffect(() => {
    if (activeTab === "proxies") void loadProxies()
    else if (activeTab === "providers") void loadProviders()
    else if (activeTab === "connections") void loadConnections(true)
  }, [activeTab, loadProxies, loadProviders, loadConnections])

  useEffect(() => {
    if (activeTab !== "connections" || !polling) return
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") {
        void loadConnections(false)
      }
    }, 2000)
    const onVisible = () => {
      if (document.visibilityState === "visible") {
        void loadConnections(false)
      }
    }
    document.addEventListener("visibilitychange", onVisible)
    return () => {
      window.clearInterval(timer)
      document.removeEventListener("visibilitychange", onVisible)
    }
  }, [activeTab, polling, loadConnections])

  const handleRefresh = () => {
    if (activeTab === "proxies") void loadProxies()
    else if (activeTab === "providers") void loadProviders()
    else void loadConnections(true)
  }

  return (
    <div className="flex flex-col gap-3">
      {error && <Alert type="warning" showIcon message={error} closable onClose={() => setError(null)} />}
      <Tabs
        activeKey={activeTab}
        onChange={(key) => setActiveTab(key as TabKey)}
        tabBarExtraContent={
          <Space size={6}>
            {activeTab === "connections" && (
              <Button
                size="small"
                icon={polling ? <PauseCircleOutlined /> : <PlayCircleOutlined />}
                onClick={() => setPolling((prev) => !prev)}
              >
                {polling ? "暂停" : "恢复"}
              </Button>
            )}
            <Button size="small" icon={<FileTextOutlined />} onClick={() => setYamlOpen(true)}>
              配置 YAML
            </Button>
            {activeTab !== "dns" && (
              <Button size="small" icon={<ReloadOutlined />} onClick={handleRefresh}>
                刷新
              </Button>
            )}
          </Space>
        }
        items={[
          {
            key: "proxies",
            label: "策略组 / 节点",
            children: (
              <M2mProxiesTab
                data={proxies}
                loading={proxiesLoading}
                onRefresh={() => void loadProxies()}
              />
            ),
          },
          {
            key: "providers",
            label: "Provider",
            children: (
              <M2mProvidersTab
                data={providers}
                loading={providersLoading}
                onRefresh={() => void loadProviders()}
              />
            ),
          },
          {
            key: "connections",
            label: "活跃连接",
            children: (
              <M2mConnectionsTab
                data={connections}
                loading={connectionsLoading}
                onRefresh={() => void loadConnections(false)}
              />
            ),
          },
          {
            key: "dns",
            label: "DNS",
            children: <M2mDnsTab />,
          },
        ]}
      />
      <M2mCandidateYamlModal open={yamlOpen} onClose={() => setYamlOpen(false)} />
    </div>
  )
}

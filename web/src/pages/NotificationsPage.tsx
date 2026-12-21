import { useState } from "react"
import { useSearchParams } from "react-router"
import { Space, Switch, Tabs, Tag, Typography } from "antd"
import { CapturedNotificationsPanel } from "./notifications/CapturedNotificationsPanel"
import { NotifyHistoryPanel } from "./notifications/NotifyHistoryPanel"

type NotificationTab = "history" | "captured"

export default function NotificationsPage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const rawTab = searchParams.get("tab")
  const activeTab: NotificationTab = rawTab === "captured" ? "captured" : "history"

  const [autoRefresh, setAutoRefresh] = useState(false)
  const [historyTotal, setHistoryTotal] = useState<number | null>(null)
  const [capturedTotal, setCapturedTotal] = useState<number | null>(null)

  const handleTabChange = (key: string) => {
    const next: NotificationTab = key === "captured" ? "captured" : "history"
    setSearchParams(next === "history" ? {} : { tab: next }, { replace: true })
  }

  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          通知数据
        </Typography.Title>
        <Space size={6}>
          <Switch size="small" checked={autoRefresh} onChange={setAutoRefresh} />
          <Typography.Text type="secondary" className="text-xs">
            自动刷新 (5s)
          </Typography.Text>
        </Space>
      </div>

      <Tabs
        activeKey={activeTab}
        onChange={handleTabChange}
        items={[
          {
            key: "history",
            label: (
              <Space size={6}>
                <span>推送通知记录</span>
                {historyTotal !== null && <Tag className="!m-0">{historyTotal}</Tag>}
              </Space>
            ),
            children: (
              <NotifyHistoryPanel
                autoRefresh={autoRefresh && activeTab === "history"}
                onTotalChange={setHistoryTotal}
              />
            ),
          },
          {
            key: "captured",
            label: (
              <Space size={6}>
                <span>捕获通知记录</span>
                {capturedTotal !== null && <Tag className="!m-0">{capturedTotal}</Tag>}
              </Space>
            ),
            children: (
              <CapturedNotificationsPanel
                autoRefresh={autoRefresh && activeTab === "captured"}
                onTotalChange={setCapturedTotal}
              />
            ),
          },
        ]}
      />
    </div>
  )
}

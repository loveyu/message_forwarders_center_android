import { useState } from "react"
import { Card, Tabs, Typography } from "antd"
import { AppCheckTab } from "./tools/AppCheckTab"
import { BluetoothScanTab } from "./tools/BluetoothScanTab"
import { CellScanTab } from "./tools/CellScanTab"
import { WifiScanTab } from "./tools/WifiScanTab"

export default function ToolsPage() {
  const [activeKey, setActiveKey] = useState("wifi")

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          实用工具箱
        </Typography.Title>
        <Typography.Text type="secondary" className="mono text-xs">
          /api/debug/tools/*
        </Typography.Text>
      </div>

      <Card size="small">
        <Tabs
          activeKey={activeKey}
          onChange={setActiveKey}
          destroyOnHidden={false}
          items={[
            { key: "wifi", label: "Wi-Fi 扫描", children: <WifiScanTab /> },
            {
              key: "bluetooth",
              label: "蓝牙扫描",
              children: <BluetoothScanTab active={activeKey === "bluetooth"} />,
            },
            { key: "cell", label: "基站扫描", children: <CellScanTab /> },
            { key: "app-check", label: "程序状态", children: <AppCheckTab /> },
          ]}
        />
      </Card>
    </div>
  )
}

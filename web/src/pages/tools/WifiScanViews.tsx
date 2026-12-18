import { Button, Empty, Space, Table, Tag, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { CopyOutlined } from "@ant-design/icons"
import type { WifiScanItem } from "@/core/api/toolsTypes"
import {
  formatWifiChannel,
  signalTagColor,
  type WifiGroupMode,
  type WifiScanGroup,
} from "./toolHelpers"
import { WifiScanMobileList } from "./WifiScanMobileList"

interface WifiScanViewsProps {
  isMobile: boolean
  groupMode: WifiGroupMode
  groups: WifiScanGroup[]
  flatItems: WifiScanItem[]
  onCopy: (label: string, text: string) => void
}

function formatTime(ms: number | null): string {
  return ms ? new Date(ms).toLocaleTimeString() : "-"
}

export function WifiScanViews({
  isMobile,
  groupMode,
  groups,
  flatItems,
  onCopy,
}: WifiScanViewsProps) {
  if (flatItems.length === 0) {
    return <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无匹配热点" />
  }

  if (isMobile) {
    return (
      <WifiScanMobileList
        groupMode={groupMode}
        groups={groups}
        flatItems={flatItems}
        onCopy={onCopy}
      />
    )
  }

  const itemColumns: ColumnsType<WifiScanItem> = [
    {
      title: "SSID",
      dataIndex: "ssid",
      width: 200,
      render: (ssid: string | null, row) => (
        <Space size={6} wrap>
          <Typography.Text strong={row.connected}>{ssid || "<隐藏网络>"}</Typography.Text>
          {row.connected && (
            <Tag color="green" className="!m-0">
              已连接
            </Tag>
          )}
        </Space>
      ),
    },
    {
      title: "BSSID",
      dataIndex: "bssid",
      width: 175,
      render: (bssid: string) => (
        <Space size={4}>
          <Typography.Text className="mono text-xs">{bssid}</Typography.Text>
          <Button
            type="text"
            size="small"
            icon={<CopyOutlined />}
            onClick={() => onCopy("BSSID", bssid)}
          />
        </Space>
      ),
    },
    {
      title: "信号",
      dataIndex: "levelDbm",
      width: 96,
      sorter: (a, b) => a.levelDbm - b.levelDbm,
      render: (dbm: number) => (
        <Tag color={signalTagColor(dbm)} className="!m-0">
          {dbm} dBm
        </Tag>
      ),
    },
    {
      title: "频段 / 信道",
      width: 175,
      render: (_, row) => (
        <Space size={4}>
          <Tag className="!m-0">{row.band}</Tag>
          <Typography.Text type="secondary" className="mono text-xs">
            {formatWifiChannel(row)}
          </Typography.Text>
        </Space>
      ),
    },
    {
      title: "加密",
      dataIndex: "security",
      width: 85,
      render: (sec: string) => <Tag className="!m-0">{sec}</Tag>,
    },
    {
      title: "发现时间",
      dataIndex: "seenAtMs",
      width: 96,
      render: (ms: number | null) => (
        <Typography.Text type="secondary" className="mono text-xs">
          {formatTime(ms)}
        </Typography.Text>
      ),
    },
  ]

  if (groupMode === "flat") {
    return (
      <Table<WifiScanItem>
        size="small"
        rowKey="bssid"
        columns={itemColumns}
        dataSource={flatItems}
        pagination={{ pageSize: 20, showSizeChanger: false }}
        scroll={{ x: 820 }}
      />
    )
  }

  const groupColumns: ColumnsType<WifiScanGroup> = [
    {
      title: groupMode === "ssid" ? "SSID" : "路由器 / 虚拟 SSID",
      dataIndex: "title",
      render: (title: string, row) => (
        <div>
          <Space size={6} wrap>
            <Typography.Text strong>{title}</Typography.Text>
            {row.items.length > 1 && (
              <Tag color="blue" className="!m-0">
                ×{row.items.length}
              </Tag>
            )}
            {row.connected && (
              <Tag color="green" className="!m-0">
                已连接
              </Tag>
            )}
          </Space>
          <div className="mono text-xs text-black/55 dark:text-white/55">{row.subtitle}</div>
        </div>
      ),
    },
    {
      title: "最强信号",
      dataIndex: "bestLevelDbm",
      width: 105,
      render: (dbm: number) => (
        <Tag color={signalTagColor(dbm)} className="!m-0">
          {dbm} dBm
        </Tag>
      ),
    },
    {
      title: "覆盖频段",
      dataIndex: "bands",
      width: 130,
      render: (bands: string[]) => (
        <Space size={4} wrap>
          {bands.map((b) => (
            <Tag key={b} className="!m-0">
              {b}
            </Tag>
          ))}
        </Space>
      ),
    },
    {
      title: "加密",
      dataIndex: "securities",
      width: 100,
      render: (secs: string[]) => (
        <Space size={4} wrap>
          {secs.map((s) => (
            <Tag key={s} className="!m-0">
              {s}
            </Tag>
          ))}
        </Space>
      ),
    },
    {
      title: "操作",
      width: 115,
      render: (_, row) => (
        <Button
          type="text"
          size="small"
          icon={<CopyOutlined />}
          onClick={() =>
            onCopy(
              row.items.length > 1 ? "全部 BSSID" : "BSSID",
              row.items.map((x) => x.bssid).join("\n"),
            )
          }
        >
          {row.items.length > 1 ? "复制全部" : "复制"}
        </Button>
      ),
    },
  ]

  return (
    <Table<WifiScanGroup>
      size="small"
      rowKey="key"
      columns={groupColumns}
      dataSource={groups}
      pagination={{ pageSize: 20, showSizeChanger: false }}
      expandable={{
        rowExpandable: (row) => row.items.length > 1,
        expandedRowRender: (row) => (
          <Table<WifiScanItem>
            size="small"
            rowKey="bssid"
            columns={itemColumns}
            dataSource={row.items}
            pagination={false}
          />
        ),
      }}
      scroll={{ x: 760 }}
    />
  )
}

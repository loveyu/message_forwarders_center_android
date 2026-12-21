import { Button, Empty, Space, Table, Tag, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { CopyOutlined } from "@ant-design/icons"
import type { BluetoothDeviceItem } from "@/core/api/toolsTypes"
import { signalTagColor } from "./toolHelpers"

interface BluetoothDeviceListProps {
  items: BluetoothDeviceItem[]
  isMobile: boolean
  pageSize?: number
  onCopy: (label: string, text: string) => void
}

export function BluetoothDeviceList({
  items,
  isMobile,
  pageSize = 15,
  onCopy,
}: BluetoothDeviceListProps) {
  if (items.length === 0) {
    return <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无设备" />
  }

  if (!isMobile) {
    const columns: ColumnsType<BluetoothDeviceItem> = [
      {
        title: "设备名称",
        dataIndex: "name",
        width: 210,
        render: (name: string | null, row) => (
          <Space size={6} wrap>
            <Typography.Text strong={row.connected || Boolean(name)}>
              {name || "<未命名设备>"}
            </Typography.Text>
            {row.connected && (
              <Tag color="green" className="!m-0">
                已连接
              </Tag>
            )}
            {!row.connected && row.bonded && (
              <Tag color="blue" className="!m-0">
                已配对
              </Tag>
            )}
          </Space>
        ),
      },
      {
        title: "MAC 地址",
        dataIndex: "address",
        width: 180,
        render: (addr: string) => (
          <Space size={4}>
            <Typography.Text className="mono text-xs">{addr}</Typography.Text>
            <Button
              type="text"
              size="small"
              icon={<CopyOutlined />}
              onClick={() => onCopy("MAC", addr)}
            />
          </Space>
        ),
      },
      {
        title: "类型",
        dataIndex: "type",
        width: 90,
        render: (t: string) => <Tag className="!m-0">{t}</Tag>,
      },
      {
        title: "信号",
        dataIndex: "rssi",
        width: 96,
        render: (rssi: number | null) =>
          rssi == null ? (
            <Typography.Text type="secondary">-</Typography.Text>
          ) : (
            <Tag color={signalTagColor(rssi, -65, -80)} className="!m-0">
              {rssi} dBm
            </Tag>
          ),
      },
      {
        title: "来源",
        dataIndex: "source",
        width: 120,
        render: (src: string) => (
          <Typography.Text type="secondary" className="mono text-xs">
            {src}
          </Typography.Text>
        ),
      },
    ]

    return (
      <Table<BluetoothDeviceItem>
        size="small"
        rowKey="address"
        columns={columns}
        dataSource={items}
        pagination={items.length > pageSize ? { pageSize, showSizeChanger: false } : false}
        scroll={{ x: 680 }}
      />
    )
  }

  return (
    <div className="flex flex-col gap-2">
      {items.map((dev) => (
        <div
          key={dev.address}
          className="rounded-lg border border-black/10 p-2.5 dark:border-white/10"
        >
          <div className="flex items-start justify-between gap-2">
            <Typography.Text strong={Boolean(dev.name)} className="min-w-0 flex-1 truncate">
              {dev.name || "<未命名设备>"}
            </Typography.Text>
            <Space size={4} className="shrink-0">
              {dev.connected && (
                <Tag color="green" className="!m-0">
                  已连接
                </Tag>
              )}
              {!dev.connected && dev.bonded && (
                <Tag color="blue" className="!m-0">
                  已配对
                </Tag>
              )}
              {dev.rssi != null && (
                <Tag color={signalTagColor(dev.rssi, -65, -80)} className="!m-0">
                  {dev.rssi} dBm
                </Tag>
              )}
            </Space>
          </div>
          <div className="mt-1 flex flex-wrap items-center justify-between gap-x-2 gap-y-1">
            <div className="flex items-center gap-1 whitespace-nowrap">
              <Typography.Text className="mono whitespace-nowrap text-xs text-black/65 dark:text-white/65">
                {dev.address}
              </Typography.Text>
              <Button
                type="text"
                size="small"
                icon={<CopyOutlined />}
                onClick={() => onCopy("MAC", dev.address)}
              />
            </div>
            <Space size={4} className="whitespace-nowrap">
              <Tag className="!m-0">{dev.type}</Tag>
              <Typography.Text type="secondary" className="mono whitespace-nowrap text-[11px]">
                {dev.source}
              </Typography.Text>
            </Space>
          </div>
        </div>
      ))}
    </div>
  )
}

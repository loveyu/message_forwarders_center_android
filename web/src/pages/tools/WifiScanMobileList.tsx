import { useState } from "react"
import { Button, Space, Tag, Typography } from "antd"
import { CopyOutlined, DownOutlined, RightOutlined } from "@ant-design/icons"
import type { WifiScanItem } from "@/core/api/toolsTypes"
import {
  formatWifiChannel,
  signalTagColor,
  type WifiGroupMode,
  type WifiScanGroup,
} from "./toolHelpers"

interface WifiScanMobileListProps {
  groupMode: WifiGroupMode
  groups: WifiScanGroup[]
  flatItems: WifiScanItem[]
  onCopy: (label: string, text: string) => void
}

export function WifiScanMobileList({
  groupMode,
  groups,
  flatItems,
  onCopy,
}: WifiScanMobileListProps) {
  const [expandedKeys, setExpandedKeys] = useState<Record<string, boolean>>({})

  const toggleExpand = (key: string) =>
    setExpandedKeys((prev) => ({ ...prev, [key]: !prev[key] }))

  if (groupMode === "flat") {
    return (
      <div className="flex flex-col gap-2">
        {flatItems.map((item) => (
          <div
            key={item.bssid}
            className="rounded-lg border border-black/10 p-2.5 dark:border-white/10"
          >
            <div className="flex items-start justify-between gap-2">
              <div className="min-w-0 flex-1">
                <Typography.Text strong className="block truncate">
                  {item.ssid || "<隐藏网络>"}
                </Typography.Text>
                <div className="mt-1 flex items-center gap-1">
                  <Typography.Text className="mono text-xs text-black/65 dark:text-white/65">
                    {item.bssid}
                  </Typography.Text>
                  <Button
                    type="text"
                    size="small"
                    icon={<CopyOutlined />}
                    onClick={() => onCopy("BSSID", item.bssid)}
                  />
                </div>
              </div>
              <Space size={4} wrap className="justify-end">
                {item.connected && (
                  <Tag color="green" className="!m-0">
                    已连接
                  </Tag>
                )}
                <Tag color={signalTagColor(item.levelDbm)} className="!m-0">
                  {item.levelDbm} dBm
                </Tag>
              </Space>
            </div>
            <div className="mt-1.5 flex flex-wrap items-center gap-1.5 text-xs">
              <Tag className="!m-0">{item.band}</Tag>
              <Typography.Text type="secondary" className="mono text-xs">
                {formatWifiChannel(item)}
              </Typography.Text>
              <Tag className="!m-0">{item.security}</Tag>
            </div>
          </div>
        ))}
      </div>
    )
  }

  return (
    <div className="flex flex-col gap-2">
      {groups.map((group) => {
        const multi = group.items.length > 1
        const expanded = !!expandedKeys[group.key]
        return (
          <div
            key={group.key}
            className="rounded-lg border border-black/10 p-2.5 dark:border-white/10"
          >
            <div
              className="flex cursor-pointer items-start justify-between gap-2"
              onClick={() => multi && toggleExpand(group.key)}
            >
              <div className="min-w-0 flex-1">
                <div className="flex items-center gap-1.5">
                  {multi && (
                    <span className="text-xs text-black/50 dark:text-white/50">
                      {expanded ? <DownOutlined /> : <RightOutlined />}
                    </span>
                  )}
                  <Typography.Text strong className="truncate">
                    {group.title}
                  </Typography.Text>
                  {multi && (
                    <Tag color="blue" className="!m-0">
                      ×{group.items.length}
                    </Tag>
                  )}
                </div>
                <div className="mono mt-1 truncate text-xs text-black/60 dark:text-white/60">
                  {group.subtitle}
                </div>
              </div>
              <Space size={4} wrap className="shrink-0 justify-end">
                {group.connected && (
                  <Tag color="green" className="!m-0">
                    已连接
                  </Tag>
                )}
                <Tag color={signalTagColor(group.bestLevelDbm)} className="!m-0">
                  {group.bestLevelDbm} dBm
                </Tag>
              </Space>
            </div>
            <div className="mt-1.5 flex flex-wrap items-center justify-between gap-1.5">
              <Space size={4} wrap>
                {group.bands.map((b) => (
                  <Tag key={b} className="!m-0">
                    {b}
                  </Tag>
                ))}
                {group.securities.map((s) => (
                  <Tag key={s} className="!m-0">
                    {s}
                  </Tag>
                ))}
              </Space>
              <Button
                type="text"
                size="small"
                icon={<CopyOutlined />}
                onClick={() =>
                  onCopy(
                    multi ? "全部 BSSID" : "BSSID",
                    group.items.map((x) => x.bssid).join("\n"),
                  )
                }
              >
                {multi ? "复制全部" : "复制"}
              </Button>
            </div>
            {multi && expanded && (
              <div className="mt-2 flex flex-col gap-1.5 border-t border-black/10 pt-2 dark:border-white/10">
                {group.items.map((sub) => (
                  <div
                    key={sub.bssid}
                    className="flex items-center justify-between gap-2 text-xs"
                  >
                    <div className="min-w-0 flex-1">
                      {groupMode === "radio" && (
                        <div className="truncate font-medium">{sub.ssid || "<隐藏网络>"}</div>
                      )}
                      <div className="mono text-black/70 dark:text-white/70">
                        {sub.bssid} · {sub.band} {sub.channel ? `CH${sub.channel}` : ""}
                      </div>
                    </div>
                    <Space size={2} className="shrink-0">
                      <Tag color={signalTagColor(sub.levelDbm)} className="!m-0">
                        {sub.levelDbm} dBm
                      </Tag>
                      <Button
                        type="text"
                        size="small"
                        icon={<CopyOutlined />}
                        onClick={() => onCopy("BSSID", sub.bssid)}
                      />
                    </Space>
                  </div>
                ))}
              </div>
            )}
          </div>
        )
      })}
    </div>
  )
}

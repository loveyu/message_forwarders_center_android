import { Card, Descriptions, Space, Tag, Typography } from "antd"
import type { CellTowerItem, M2mData, NetworkData } from "@/core/api/types"

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

function cellTypeColor(type: string): string {
  if (type === "NR") return "purple"
  if (type === "LTE") return "blue"
  if (type === "WCDMA") return "cyan"
  return "default"
}

function formatCellMeta(cell: CellTowerItem): string {
  const parts: string[] = []
  if (cell.operatorName) parts.push(cell.operatorName)
  else if (cell.mcc && cell.mnc) parts.push(`${cell.mcc}-${cell.mnc}`)
  if (cell.tacOrLac != null) {
    const areaLabel = cell.type === "NR" || cell.type === "LTE" ? "TAC" : "LAC"
    parts.push(`${areaLabel} ${cell.tacOrLac}`)
  }
  if (cell.pciOrPsc != null) {
    const phyLabel = cell.type === "WCDMA" ? "PSC" : "PCI"
    parts.push(`${phyLabel} ${cell.pciOrPsc}`)
  }
  if (cell.dbm != null) parts.push(`${cell.dbm} dBm`)
  return parts.join(" · ")
}

interface NetworkM2mCardProps {
  net?: NetworkData
  m2m?: M2mData
  loading: boolean
  isMobile: boolean
}

/** 概览页「网络与 M2M / VPN」状态卡片。 */
export function NetworkM2mCard({ net, m2m, loading, isMobile }: NetworkM2mCardProps) {
  return (
    <Card size="small" title="网络与 M2M / VPN" loading={loading}>
      <Descriptions
        size="small"
        column={{ xs: 1, sm: 2 }}
        bordered
        styles={{ label: { whiteSpace: "nowrap", width: isMobile ? 88 : undefined } }}
      >
        <Descriptions.Item label="网络类型">
          <Tag color="cyan">{net?.networkType ?? "无网络"}</Tag>
        </Descriptions.Item>
        <Descriptions.Item label="屏幕状态">
          <Tag color={net?.screenOn ? "green" : "default"}>
            {net?.screenOn ? "亮屏" : "息屏"}
          </Tag>
        </Descriptions.Item>
        <Descriptions.Item label="SSID">
          <span className="break-all">{net?.ssid ?? "-"}</span>
        </Descriptions.Item>
        <Descriptions.Item label="BSSID">
          <span className="mono break-all text-xs">{net?.bssid ?? "-"}</span>
        </Descriptions.Item>
        <Descriptions.Item label="主 IP" span={2}>
          <span className="mono break-all text-xs">{net?.ipAddress ?? "-"}</span>
        </Descriptions.Item>
        <Descriptions.Item label="本机 IPv4" span={2}>
          {net?.allLocalIpv4?.length ? (
            <Space wrap size={4}>
              {net.allLocalIpv4.map((ip) => (
                <Tag key={ip} className="mono !m-0">
                  {ip}
                </Tag>
              ))}
            </Space>
          ) : (
            "-"
          )}
        </Descriptions.Item>
        <Descriptions.Item label="本机 IPv6" span={2}>
          {net?.allLocalIpv6?.length ? (
            <Space wrap size={4}>
              {net.allLocalIpv6.map((ip) => (
                <Tag key={ip} className="mono !m-0 max-w-full !whitespace-normal break-all">
                  {ip}
                </Tag>
              ))}
            </Space>
          ) : (
            "-"
          )}
        </Descriptions.Item>
        <Descriptions.Item label="基站信息" span={2}>
          {net?.cellTowers?.length ? (
            <div className="space-y-1">
              {net.cellTowers.map((cell) => {
                const meta = formatCellMeta(cell)
                return (
                  <div key={cell.id} className="flex flex-wrap items-center gap-1.5 text-xs">
                    <Tag color={cellTypeColor(cell.type)} className="!m-0">
                      {cell.type}
                    </Tag>
                    <span className="mono break-all">{cell.id}</span>
                    {meta && <Typography.Text type="secondary">{meta}</Typography.Text>}
                  </div>
                )
              })}
            </div>
          ) : net?.cellPermissionGranted === false ? (
            <Typography.Text type="secondary" className="text-xs">
              未授定位权限
            </Typography.Text>
          ) : (
            "-"
          )}
        </Descriptions.Item>
        <Descriptions.Item label="M2M 状态">
          <Tag color={m2m?.enabled ? "blue" : "default"}>
            {m2m?.runtimeStatus ?? "UNKNOWN"}
          </Tag>
        </Descriptions.Item>
        <Descriptions.Item label="当前通道">
          {m2m?.runningCandidateName || m2m?.activeCandidateName || "-"}
        </Descriptions.Item>
        {m2m?.traffic && (
          <Descriptions.Item label="M2M 流量" span={2}>
            ↓ {formatBytes(m2m.traffic.totalRxBytes)} ({formatBytes(m2m.traffic.rxSpeed)}/s)
            {" · "}↑ {formatBytes(m2m.traffic.totalTxBytes)} ({formatBytes(m2m.traffic.txSpeed)}/s)
          </Descriptions.Item>
        )}
      </Descriptions>
    </Card>
  )
}

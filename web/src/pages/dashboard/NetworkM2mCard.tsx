import { useState } from "react"
import { useNavigate } from "react-router"
import { App as AntdApp, Button, Card, Descriptions, List, Modal, Space, Tag, Typography } from "antd"
import { debugApi } from "@/core/api/endpoints"
import type { CellTowerItem, M2mBatchResponse, M2mData, NetworkData } from "@/core/api/types"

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
  onRefresh?: () => void
}

/** 概览页「网络与 M2M / VPN」状态卡片，包含 M2M 批量下载 / 校验 / 测试入口。 */
export function NetworkM2mCard({ net, m2m, loading, isMobile, onRefresh }: NetworkM2mCardProps) {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const [batchLoading, setBatchLoading] = useState<string | null>(null)
  const [modalTitle, setModalTitle] = useState<string | null>(null)
  const [batchData, setBatchData] = useState<M2mBatchResponse | null>(null)

  const runBatchAction = async (
    action: "m2mBatchDownload" | "m2mBatchValidate" | "m2mBatchTest",
    title: string,
  ) => {
    setBatchLoading(action)
    setModalTitle(title)
    setBatchData(null)
    try {
      const res = (await debugApi.runAction(action, undefined, 120_000)) as M2mBatchResponse
      setBatchData(res)
      if (action === "m2mBatchDownload") onRefresh?.()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "操作失败")
      setModalTitle(null)
    } finally {
      setBatchLoading(null)
    }
  }

  const handleResetAuto = async () => {
    setBatchLoading("m2mSetAuto")
    try {
      await debugApi.runAction("m2mSetAuto")
      message.success("已恢复自动规则模式")
      onRefresh?.()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "恢复自动失败")
    } finally {
      setBatchLoading(null)
    }
  }

  return (
    <Card
      size="small"
      title="网络与 M2M / VPN"
      loading={loading}
      extra={
        m2m?.runtimeStatus === "running" && (
          <Button size="small" type="link" onClick={() => navigate("/m2m-proxies")}>
            代理与连接
          </Button>
        )
      }
    >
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
            <div className="flex flex-col gap-1">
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
          <Space size={4} wrap>
            <Tag color={m2m?.enabled ? "blue" : "default"}>
              {m2m?.runtimeStatus ?? "UNKNOWN"}
            </Tag>
            {m2m?.switchMode && (
              <Tag color={m2m.switchMode === "manual" ? "orange" : "green"}>
                {m2m.switchMode === "manual" ? "当前网络临时" : "自动规则"}
              </Tag>
            )}
            {m2m?.needsRestart && (
              <Tag color="red">需重启生效</Tag>
            )}
          </Space>
        </Descriptions.Item>
        <Descriptions.Item label="当前通道">
          {m2m?.runningCandidateName || m2m?.activeCandidateName || "-"}
          {m2m?.pendingSwitchCandidateName && (
            <Typography.Text type="secondary" className="ml-1.5 text-xs">
              (待切换: {m2m.pendingSwitchCandidateName})
            </Typography.Text>
          )}
        </Descriptions.Item>
        {m2m?.needsRestart && m2m.restartReason && (
          <Descriptions.Item label="待生效变更" span={2}>
            <Typography.Text type="danger" className="text-xs">
              {m2m.restartReason}
            </Typography.Text>
          </Descriptions.Item>
        )}
        {m2m?.lastSwitchReason && (
          <Descriptions.Item label="决策原因" span={2}>
            <Typography.Text type="secondary" className="text-xs">
              {m2m.lastSwitchReason}
            </Typography.Text>
          </Descriptions.Item>
        )}
        {m2m?.traffic && (
          <Descriptions.Item label="M2M 流量" span={2}>
            ↓ {formatBytes(m2m.traffic.totalRxBytes)} ({formatBytes(m2m.traffic.rxSpeed)}/s)
            {" · "}↑ {formatBytes(m2m.traffic.totalTxBytes)} ({formatBytes(m2m.traffic.txSpeed)}/s)
          </Descriptions.Item>
        )}
        {m2m?.hasVpnConfig && (
          <Descriptions.Item label="批量操作" span={2}>
            <Space wrap size={6}>
              <Button
                size="small"
                loading={batchLoading === "m2mBatchDownload"}
                disabled={batchLoading !== null}
                onClick={() => runBatchAction("m2mBatchDownload", "批量下载全部配置")}
              >
                批量下载
              </Button>
              <Button
                size="small"
                loading={batchLoading === "m2mBatchValidate"}
                disabled={batchLoading !== null}
                onClick={() => runBatchAction("m2mBatchValidate", "批量校验全部配置")}
              >
                批量校验
              </Button>
              <Button
                size="small"
                loading={batchLoading === "m2mBatchTest"}
                disabled={batchLoading !== null}
                onClick={() => runBatchAction("m2mBatchTest", "批量测试全部 URL")}
              >
                批量测试
              </Button>
              {m2m.switchMode === "manual" && (
                <Button
                  size="small"
                  type="primary"
                  loading={batchLoading === "m2mSetAuto"}
                  disabled={batchLoading !== null}
                  onClick={handleResetAuto}
                >
                  恢复自动
                </Button>
              )}
            </Space>
          </Descriptions.Item>
        )}
      </Descriptions>

      <Modal
        open={modalTitle !== null}
        title={
          <Space>
            <span>{modalTitle}</span>
            {batchData?.summary && (
              <Tag color={batchData.summary.failed === 0 ? "green" : "red"}>
                成功 {batchData.summary.succeeded} / 失败 {batchData.summary.failed}
              </Tag>
            )}
          </Space>
        }
        onCancel={() => {
          if (!batchLoading) setModalTitle(null)
        }}
        closable={!batchLoading}
        maskClosable={!batchLoading}
        keyboard={!batchLoading}
        footer={null}
        width={560}
      >
        {batchLoading ? (
          <Typography.Text type="secondary">正在逐项处理，请稍候…</Typography.Text>
        ) : (
          <List
            size="small"
            dataSource={batchData?.results ?? []}
            renderItem={(item) => (
              <List.Item>
                <List.Item.Meta
                  title={
                    <Space size={6}>
                      <Tag color={item.success ? "green" : "red"} className="!m-0">
                        {item.success ? "OK" : "FAIL"}
                      </Tag>
                      <span className="mono">{item.name}</span>
                    </Space>
                  }
                  description={<span className="text-xs">{item.message}</span>}
                />
              </List.Item>
            )}
          />
        )}
      </Modal>
    </Card>
  )
}

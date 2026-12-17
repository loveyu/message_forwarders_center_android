import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Col,
  Descriptions,
  Row,
  Space,
  Statistic,
  Table,
  Tag,
  Typography,
} from "antd"
import {
  PlayCircleOutlined,
  ReloadOutlined,
  StopOutlined,
  SyncOutlined,
  WifiOutlined,
} from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { useNavigate } from "react-router"
import { getDebugApiConnectionHint } from "@/core/api/client"
import { debugApi } from "@/core/api/endpoints"
import type { CellTowerItem, ComponentItem } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"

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

export default function DashboardPage() {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)
  const isMobile = useIsMobile()
  const actionBtnSize = isMobile ? "small" : "middle"

  const statusQ = useQuery({
    queryKey: ["status"],
    queryFn: () => debugApi.getStatus(),
    enabled: Boolean(token),
    refetchInterval: 5_000,
  })
  const compSummaryQ = useQuery({
    queryKey: ["components", "summary"],
    queryFn: () => debugApi.getComponents({ summary: true }),
    enabled: Boolean(token),
    refetchInterval: 5_000,
  })
  const networkQ = useQuery({
    queryKey: ["network"],
    queryFn: () => debugApi.getNetwork(),
    enabled: Boolean(token),
    refetchInterval: 10_000,
  })
  const m2mQ = useQuery({
    queryKey: ["m2m"],
    queryFn: () => debugApi.getM2m(),
    enabled: Boolean(token),
    refetchInterval: 10_000,
  })

  const actionMutation = useMutation({
    mutationFn: (action: string) => debugApi.runAction(action),
    onSuccess: (_, action) => {
      message.success(`操作已执行: ${action}`)
      void queryClient.invalidateQueries({ queryKey: ["status"] })
      void queryClient.invalidateQueries({ queryKey: ["components"] })
      void queryClient.invalidateQueries({ queryKey: ["network"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "操作失败"),
  })

  const status = statusQ.data
  const statusErrorHint = statusQ.isError ? getDebugApiConnectionHint(statusQ.error) : null
  const summary = compSummaryQ.data
  const net = networkQ.data
  const m2m = m2mQ.data

  const refreshAll = () => {
    void queryClient.invalidateQueries({ queryKey: ["status"] })
    void queryClient.invalidateQueries({ queryKey: ["components"] })
    void queryClient.invalidateQueries({ queryKey: ["network"] })
    void queryClient.invalidateQueries({ queryKey: ["m2m"] })
  }

  return (
    <div className="space-y-4">
      {statusQ.isError && (
        <Alert
          type={statusErrorHint?.alertType ?? "error"}
          showIcon
          title={statusErrorHint?.title ?? "无法获取设备状态"}
          description={statusQ.error instanceof Error ? statusQ.error.message : "未知错误"}
        />
      )}

      <div className="flex flex-wrap items-center justify-between gap-2">
        <Typography.Title level={4} className="!mb-0">
          运行概览
        </Typography.Title>
        <Space wrap size={isMobile ? 6 : 8}>
          <Button size={actionBtnSize} icon={<ReloadOutlined />} onClick={refreshAll}>
            刷新
          </Button>
          <Button
            size={actionBtnSize}
            type="primary"
            icon={<PlayCircleOutlined />}
            disabled={status?.service.running}
            loading={actionMutation.isPending && actionMutation.variables === "start"}
            onClick={() => actionMutation.mutate("start")}
          >
            启动服务
          </Button>
          <Button
            size={actionBtnSize}
            danger
            icon={<StopOutlined />}
            disabled={!status?.service.running}
            loading={actionMutation.isPending && actionMutation.variables === "stop"}
            onClick={() => actionMutation.mutate("stop")}
          >
            停止服务
          </Button>
          <Button
            size={actionBtnSize}
            icon={<SyncOutlined />}
            loading={actionMutation.isPending && actionMutation.variables === "reload"}
            onClick={() => actionMutation.mutate("reload")}
          >
            重载配置
          </Button>
          <Button
            size={actionBtnSize}
            loading={actionMutation.isPending && actionMutation.variables === "tick"}
            onClick={() => actionMutation.mutate("tick")}
          >
            触发 Tick
          </Button>
          <Button
            size={actionBtnSize}
            icon={<WifiOutlined />}
            loading={actionMutation.isPending && actionMutation.variables === "refreshNetwork"}
            onClick={() => actionMutation.mutate("refreshNetwork")}
          >
            刷新网络
          </Button>
        </Space>
      </div>

      <Row gutter={[12, 12]}>
        <Col xs={12} sm={6}>
          <Card size="small">
            <Statistic
              title="组件总数 / 运行中"
              value={summary?.runningCount ?? 0}
              suffix={`/ ${summary?.total ?? 0}`}
            />
          </Card>
        </Col>
        <Col xs={12} sm={6}>
          <Card size="small">
            <Statistic
              title="异常组件"
              value={summary?.errorCount ?? 0}
              valueStyle={{ color: (summary?.errorCount ?? 0) > 0 ? "#cf1322" : undefined }}
            />
          </Card>
        </Col>
        <Col xs={12} sm={6}>
          <Card size="small">
            <Statistic title="已接收消息" value={status?.service.receivedCount ?? 0} />
          </Card>
        </Col>
        <Col xs={12} sm={6}>
          <Card size="small">
            <Statistic title="已转发消息" value={status?.service.forwardedCount ?? 0} />
          </Card>
        </Col>
      </Row>

      <Row gutter={[12, 12]}>
        <Col xs={24} lg={12}>
          <Card size="small" title="服务与运行环境" loading={statusQ.isLoading}>
            {status && (
              <Descriptions
                size="small"
                column={{ xs: 1, sm: 2 }}
                bordered
                styles={{ label: { whiteSpace: "nowrap", width: isMobile ? 88 : undefined } }}
              >
                <Descriptions.Item label="应用包名">
                  <span className="mono break-all text-xs">{status.app.packageName}</span>
                </Descriptions.Item>
                <Descriptions.Item label="版本">
                  <span className="break-all">
                    {status.app.versionName} ({status.app.gitBranch})
                  </span>
                </Descriptions.Item>
                <Descriptions.Item label="服务状态">
                  <Tag color={status.service.running ? "success" : "default"}>
                    {status.service.running ? "运行中" : "未运行"}
                  </Tag>
                  <Tag color={status.service.alive ? "processing" : "default"}>
                    {status.service.alive ? "Alive" : "Dead"}
                  </Tag>
                </Descriptions.Item>
                <Descriptions.Item label="日志等级">
                  <Tag color="blue">{status.runtime.logLevel}</Tag>
                  <Typography.Text type="secondary" className="text-xs">
                    缓存 {status.runtime.bufferedLogCount} 条
                  </Typography.Text>
                </Descriptions.Item>
                <Descriptions.Item label="收发开关">
                  <Tag color={status.service.receivingEnabled ? "green" : "default"}>
                    接收:{status.service.receivingEnabled ? "开" : "关"}
                  </Tag>
                  <Tag color={status.service.forwardingEnabled ? "green" : "default"}>
                    转发:{status.service.forwardingEnabled ? "开" : "关"}
                  </Tag>
                </Descriptions.Item>
                <Descriptions.Item label="保活锁">
                  <Tag color={status.service.wakeLockEnabled ? "orange" : "default"}>
                    Wake:{status.service.wakeLockEnabled ? "开" : "关"}
                  </Tag>
                  <Tag color={status.service.wifiLockEnabled ? "orange" : "default"}>
                    WiFi:{status.service.wifiLockEnabled ? "开" : "关"}
                  </Tag>
                </Descriptions.Item>
                <Descriptions.Item label="当前前台页" span={2}>
                  <span className="mono text-xs">{status.runtime.currentActivity ?? "后台"}</span>
                </Descriptions.Item>
                <Descriptions.Item label="配置 URL" span={2}>
                  <span className="mono break-all text-xs">
                    {status.service.configUrl || "未设置"}
                  </span>
                </Descriptions.Item>
              </Descriptions>
            )}
          </Card>
        </Col>

        <Col xs={24} lg={12}>
          <Card size="small" title="网络与 M2M / VPN" loading={networkQ.isLoading}>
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
                  {" · "}↑ {formatBytes(m2m.traffic.totalTxBytes)} (
                  {formatBytes(m2m.traffic.txSpeed)}/s)
                </Descriptions.Item>
              )}
            </Descriptions>
          </Card>
        </Col>
      </Row>

      <Card
        size="small"
        title={`异常或未就绪组件 (${summary?.problemItems?.length ?? 0})`}
        extra={
          <Button type="link" size="small" onClick={() => navigate("/components")}>
            查看全部组件
          </Button>
        }
      >
        <Table<ComponentItem>
          size="small"
          rowKey="id"
          pagination={false}
          scroll={{ x: 640 }}
          dataSource={summary?.problemItems ?? []}
          locale={{ emptyText: "当前无异常组件" }}
          columns={[
            { title: "类型", dataIndex: "type", width: 130, render: (v: string) => <Tag>{v}</Tag> },
            { title: "名称 / ID", dataIndex: "name", width: 200 },
            {
              title: "状态",
              width: 120,
              render: (_, r) => (
                <Space size={4}>
                  <Tag color={r.enabled ? "blue" : "default"}>{r.enabled ? "启用" : "禁用"}</Tag>
                  <Tag color={r.running ? "success" : "warning"}>
                    {r.running ? "运行" : "未运行"}
                  </Tag>
                </Space>
              ),
            },
            {
              title: "错误 / 详情",
              render: (_, r) => (
                <Typography.Text type={r.error ? "danger" : "secondary"} className="text-xs">
                  {r.error || r.notEnabledReason || r.details || "-"}
                </Typography.Text>
              ),
            },
          ]}
        />
      </Card>
    </div>
  )
}

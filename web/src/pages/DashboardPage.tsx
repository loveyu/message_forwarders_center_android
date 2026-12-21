import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Col,
  Descriptions,
  Popconfirm,
  Row,
  Space,
  Statistic,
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
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"
import { NetworkM2mCard } from "./dashboard/NetworkM2mCard"
import { ProblemComponentsCard } from "./dashboard/ProblemComponentsCard"

export default function DashboardPage() {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const canPoll = Boolean(token) && !authRequired
  const isMobile = useIsMobile()
  const actionBtnSize = isMobile ? "small" : "middle"

  const statusQ = useQuery({
    queryKey: ["status"],
    queryFn: ({ signal }) => debugApi.getStatus(undefined, { signal }),
    enabled: canPoll,
    refetchInterval: 5_000,
    retry: false,
  })
  const compSummaryQ = useQuery({
    queryKey: ["components", "summary"],
    queryFn: ({ signal }) => debugApi.getComponents({ summary: true }, { signal }),
    enabled: canPoll,
    refetchInterval: 5_000,
    retry: false,
  })
  const networkQ = useQuery({
    queryKey: ["network"],
    queryFn: ({ signal }) => debugApi.getNetwork(undefined, { signal }),
    enabled: canPoll,
    refetchInterval: 10_000,
    retry: false,
  })
  const m2mQ = useQuery({
    queryKey: ["m2m"],
    queryFn: ({ signal }) => debugApi.getM2m({ signal }),
    enabled: canPoll,
    refetchInterval: 10_000,
    retry: false,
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

  const refreshAll = () => {
    void queryClient.invalidateQueries({ queryKey: ["status"] })
    void queryClient.invalidateQueries({ queryKey: ["components"] })
    void queryClient.invalidateQueries({ queryKey: ["network"] })
    void queryClient.invalidateQueries({ queryKey: ["m2m"] })
  }

  return (
    <div className="flex flex-col gap-4">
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
            disabled={status?.service.running || actionMutation.isPending}
            loading={actionMutation.isPending && actionMutation.variables === "start"}
            onClick={() => actionMutation.mutate("start")}
          >
            启动服务
          </Button>
          <Popconfirm
            title="确认停止 FlowGate 转发服务？"
            description="停止后将中断消息接收与转发"
            onConfirm={() => actionMutation.mutate("stop")}
            disabled={!status?.service.running || actionMutation.isPending}
          >
            <Button
              size={actionBtnSize}
              danger
              icon={<StopOutlined />}
              disabled={!status?.service.running || actionMutation.isPending}
              loading={actionMutation.isPending && actionMutation.variables === "stop"}
            >
              停止服务
            </Button>
          </Popconfirm>
          <Popconfirm
            title="确认按持久化配置重载全部组件？"
            description="将重建转发组件并丢弃未持久化的临时热加载配置"
            onConfirm={() => actionMutation.mutate("reload")}
            disabled={actionMutation.isPending}
          >
            <Button
              size={actionBtnSize}
              icon={<SyncOutlined />}
              disabled={actionMutation.isPending}
              loading={actionMutation.isPending && actionMutation.variables === "reload"}
            >
              重载配置
            </Button>
          </Popconfirm>
          <Button
            size={actionBtnSize}
            disabled={actionMutation.isPending}
            loading={actionMutation.isPending && actionMutation.variables === "tick"}
            onClick={() => actionMutation.mutate("tick")}
          >
            触发 Tick
          </Button>
          <Button
            size={actionBtnSize}
            icon={<WifiOutlined />}
            disabled={actionMutation.isPending}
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
          <NetworkM2mCard
            net={networkQ.data}
            m2m={m2mQ.data}
            loading={networkQ.isLoading}
            isMobile={isMobile}
            onRefresh={() => {
              void m2mQ.refetch()
            }}
          />
        </Col>
      </Row>

      <ProblemComponentsCard
        items={summary?.problemItems ?? []}
        onViewAll={() => navigate("/components")}
      />
    </div>
  )
}

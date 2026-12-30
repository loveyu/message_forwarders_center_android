import { useEffect, useRef, useState } from "react"
import { Alert, App as AntdApp, Button, Empty, Space, Spin, Table, Tag, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { CopyOutlined, RadarChartOutlined, ReloadOutlined } from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { copyCodeText } from "@/components/codeTextUtils"
import { debugApi } from "@/core/api/endpoints"
import type { CellScanData } from "@/core/api/toolsTypes"
import type { CellTowerItem } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"
import { signalTagColor } from "./toolHelpers"

function formatPlmn(row: CellTowerItem): string {
  return row.mcc && row.mnc ? `${row.mcc}-${row.mnc}` : "-"
}

function formatAutomateLine(row: CellTowerItem): string {
  return `${row.id}:${row.dbm ?? ""}`
}

export function CellScanTab() {
  const { message } = AntdApp.useApp()
  const isMobile = useIsMobile()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const [data, setData] = useState<CellScanData | null>(null)
  const reqIdRef = useRef(0)

  const scanMutation = useMutation({
    mutationFn: async (refresh: boolean) => {
      const reqId = ++reqIdRef.current
      const res = await debugApi.scanCellTowers({ refresh })
      return { reqId, res }
    },
    onSuccess: ({ reqId, res }) => {
      if (reqId === reqIdRef.current) setData(res)
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "基站扫描失败"),
  })

  useEffect(() => {
    if (!token || authRequired) return
    scanMutation.mutate(false)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [token, authRequired])

  const copyText = async (label: string, text: string) => {
    const ok = await copyCodeText(text)
    if (ok) message.success(`已复制 ${label}`)
    else message.error("复制失败")
  }

  const columns: ColumnsType<CellTowerItem> = [
    {
      title: "制式",
      dataIndex: "type",
      width: 80,
      render: (type: string, row) => (
        <Tag color={row.registered ? "blue" : "default"} className="!m-0">
          {type}
        </Tag>
      ),
    },
    {
      title: "状态",
      dataIndex: "registered",
      width: 85,
      render: (reg: boolean) => (
        <Tag color={reg ? "green" : "default"} className="!m-0">
          {reg ? "主小区" : "邻区"}
        </Tag>
      ),
    },
    {
      title: "基站 ID",
      dataIndex: "id",
      width: 205,
      render: (id: string, row) => (
        <Space size={4}>
          <Typography.Text className="mono text-xs">{id}</Typography.Text>
          <Button
            type="text"
            size="small"
            icon={<CopyOutlined />}
            title="复制 Automate 格式 (id:dbm)"
            onClick={() => void copyText("基站", formatAutomateLine(row))}
          />
        </Space>
      ),
    },
    {
      title: "信号",
      dataIndex: "dbm",
      width: 96,
      render: (dbm: number | null) =>
        dbm == null ? (
          "-"
        ) : (
          <Tag color={signalTagColor(dbm, -90, -108)} className="!m-0">
            {dbm} dBm
          </Tag>
        ),
    },
    {
      title: "CI / NCI",
      dataIndex: "cellId",
      width: 130,
      render: (cid: number) => (
        <Typography.Text className="mono text-xs">{cid > 0 ? cid : "-"}</Typography.Text>
      ),
    },
    {
      title: "TAC/LAC",
      dataIndex: "tacOrLac",
      width: 96,
      render: (v: number | null) => v ?? "-",
    },
    {
      title: "PCI/PSC",
      dataIndex: "pciOrPsc",
      width: 85,
      render: (v: number | null) => v ?? "-",
    },
    {
      title: "运营商 / PLMN",
      width: 155,
      render: (_, row) => (
        <span className="text-xs">
          {row.operatorName || "-"}{" "}
          <Typography.Text type="secondary" className="mono">
            ({formatPlmn(row)})
          </Typography.Text>
        </span>
      ),
    },
  ]

  return (
    <div className="flex flex-col gap-3">
      <Space wrap size="small">
        <Button
          type="primary"
          size="small"
          icon={<RadarChartOutlined />}
          loading={scanMutation.isPending}
          onClick={() => scanMutation.mutate(true)}
        >
          主动扫描
        </Button>
        <Button
          size="small"
          icon={<ReloadOutlined />}
          loading={scanMutation.isPending}
          onClick={() => scanMutation.mutate(false)}
        >
          读缓存
        </Button>
        {data && data.items.length > 0 && (
          <Button
            size="small"
            icon={<CopyOutlined />}
            onClick={() =>
              void copyText("Automate 基站列表", data.items.map(formatAutomateLine).join("\n"))
            }
          >
            复制 Automate 格式
          </Button>
        )}
        {data && (
          <Button
            size="small"
            icon={<CopyOutlined />}
            onClick={() => void copyText("JSON", JSON.stringify(data, null, 2))}
          >
            JSON
          </Button>
        )}
      </Space>

      {data && (
        <div className="flex flex-wrap items-center gap-1.5 text-xs">
          <Tag color={data.locationPermissionGranted ? "blue" : "red"} className="!m-0">
            定位权限 {data.locationPermissionGranted ? "正常" : "缺失"}
          </Tag>
          <Tag color="green" className="!m-0">
            主服务小区 {data.registeredCount}
          </Tag>
          <Tag className="!m-0">总可见 {data.totalCount}</Tag>
          {data.operatorName && <Tag className="!m-0">{data.operatorName}</Tag>}
          <Tag className="!m-0">时间 {new Date(data.scannedAtMs).toLocaleTimeString()}</Tag>
        </div>
      )}

      {data?.note && <Alert type="warning" showIcon title={data.note} />}

      {!data && scanMutation.isPending ? (
        <div className="flex justify-center py-8">
          <Spin />
        </div>
      ) : data && data.items.length === 0 ? (
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="未检测到可见基站" />
      ) : data && isMobile ? (
        <div className="flex flex-col gap-2">
          {data.items.map((row) => (
            <div
              key={`${row.type}-${row.id}-${row.pciOrPsc ?? ""}-${row.registered}`}
              className="rounded-lg border border-black/10 p-2.5 dark:border-white/10"
            >
              <div className="flex items-center justify-between gap-2">
                <Space size={4} wrap>
                  <Tag color={row.registered ? "blue" : "default"} className="!m-0">
                    {row.type}
                  </Tag>
                  <Tag color={row.registered ? "green" : "default"} className="!m-0">
                    {row.registered ? "主小区" : "邻区"}
                  </Tag>
                  <Typography.Text strong className="mono text-xs">
                    {row.id}
                  </Typography.Text>
                </Space>
                {row.dbm != null && (
                  <Tag color={signalTagColor(row.dbm, -90, -108)} className="!m-0">
                    {row.dbm} dBm
                  </Tag>
                )}
              </div>
              <div className="mt-1.5 flex items-center justify-between gap-2 text-xs text-black/65 dark:text-white/65">
                <div className="mono break-all">
                  {row.cellId > 0 ? `CI=${row.cellId} · ` : ""}
                  {row.tacOrLac != null ? `TAC=${row.tacOrLac} · ` : ""}
                  {row.pciOrPsc != null ? `PCI=${row.pciOrPsc} · ` : ""}
                  {row.operatorName || "-"} ({formatPlmn(row)})
                </div>
                <Button
                  type="text"
                  size="small"
                  icon={<CopyOutlined />}
                  onClick={() => void copyText("基站", formatAutomateLine(row))}
                />
              </div>
            </div>
          ))}
        </div>
      ) : data ? (
        <Table<CellTowerItem>
          size="small"
          rowKey={(r) => `${r.type}-${r.id}-${r.pciOrPsc ?? ""}-${r.registered}`}
          columns={columns}
          dataSource={data.items}
          pagination={false}
          scroll={{ x: 900 }}
        />
      ) : null}
    </div>
  )
}

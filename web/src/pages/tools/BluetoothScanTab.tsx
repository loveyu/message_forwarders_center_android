import { useEffect, useMemo, useState } from "react"
import {
  Alert,
  App as AntdApp,
  Button,
  Collapse,
  Input,
  InputNumber,
  Progress,
  Segmented,
  Space,
  Switch,
  Tag,
  Typography,
} from "antd"
import { CopyOutlined, PlayCircleOutlined, ReloadOutlined, StopOutlined } from "@ant-design/icons"
import { useMutation, useQuery } from "@tanstack/react-query"
import { copyCodeText } from "@/components/codeTextUtils"
import { debugApi } from "@/core/api/endpoints"
import type {
  BluetoothDeviceItem,
  BluetoothScanData,
  BluetoothScanMode,
} from "@/core/api/toolsTypes"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"
import { BluetoothDeviceList } from "./BluetoothDeviceList"

const MODE_OPTIONS: { label: string; value: BluetoothScanMode }[] = [
  { label: "BLE + 经典", value: "all" },
  { label: "仅 BLE", value: "ble" },
  { label: "仅经典", value: "classic" },
]

interface BluetoothScanTabProps {
  active: boolean
}

export function BluetoothScanTab({ active }: BluetoothScanTabProps) {
  const { message } = AntdApp.useApp()
  const isMobile = useIsMobile()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const [mode, setMode] = useState<BluetoothScanMode>("all")
  const [durationSec, setDurationSec] = useState<number>(8)
  const [hideUnnamed, setHideUnnamed] = useState<boolean>(true)
  const [keyword, setKeyword] = useState<string>("")
  const [snapshot, setSnapshot] = useState<BluetoothScanData | null>(null)

  const statusQuery = useQuery({
    queryKey: ["tools", "bluetooth"],
    queryFn: ({ signal }) => debugApi.getBluetoothStatus({ signal }),
    enabled: active && Boolean(token) && !authRequired,
    retry: false,
    refetchInterval: (q) =>
      active && Boolean(token) && !authRequired && q.state.data?.scanning ? 1200 : false,
  })

  useEffect(() => {
    if (statusQuery.data) setSnapshot(statusQuery.data)
  }, [statusQuery.data])

  const startMutation = useMutation({
    mutationFn: () => debugApi.startBluetoothScan({ mode, durationMs: durationSec * 1000 }),
    onSuccess: (res) => {
      setSnapshot(res)
      void statusQuery.refetch()
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "启动蓝牙扫描失败"),
  })

  const stopMutation = useMutation({
    mutationFn: () => debugApi.stopBluetoothScan(),
    onSuccess: (res) => {
      setSnapshot(res)
      void statusQuery.refetch()
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "停止扫描失败"),
  })

  const copyText = (label: string, text: string) => {
    void copyCodeText(text).then((ok) => {
      if (ok) message.success(`已复制 ${label}`)
      else message.error("复制失败")
    })
  }

  const filterList = useMemo(() => {
    const q = keyword.trim().toLowerCase()
    return (list: BluetoothDeviceItem[], applyUnnamed: boolean) =>
      list.filter((d) => {
        if (applyUnnamed && hideUnnamed && !d.name?.trim()) return false
        if (!q) return true
        return (
          (d.name?.toLowerCase().includes(q) ?? false) ||
          d.address.toLowerCase().includes(q) ||
          d.type.toLowerCase().includes(q) ||
          d.source.toLowerCase().includes(q)
        )
      })
  }, [keyword, hideUnnamed])

  const data = snapshot
  const connectedList = filterList(data?.connectedDevices ?? [], false)
  const discoveredList = filterList(data?.discoveredDevices ?? [], true)
  const bondedList = filterList(data?.bondedDevices ?? [], false)
  const hiddenUnnamedCount = (data?.discoveredDevices ?? []).filter((d) => !d.name?.trim()).length

  const progressPercent =
    data?.scanning && data.durationMs > 0
      ? Math.min(100, Math.round((data.elapsedMs / data.durationMs) * 100))
      : 0

  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Space wrap size="small">
          <Segmented<BluetoothScanMode>
            size="small"
            value={mode}
            onChange={setMode}
            options={MODE_OPTIONS}
          />
          <Space size={4}>
            <Typography.Text type="secondary" className="text-xs">
              秒
            </Typography.Text>
            <InputNumber
              size="small"
              min={2}
              max={30}
              value={durationSec}
              onChange={(v) => setDurationSec(v ?? 8)}
              className="!w-14"
            />
          </Space>
          {data?.scanning ? (
            <Button
              danger
              size="small"
              icon={<StopOutlined />}
              loading={stopMutation.isPending}
              onClick={() => stopMutation.mutate()}
            >
              停止
            </Button>
          ) : (
            <Button
              type="primary"
              size="small"
              icon={<PlayCircleOutlined />}
              loading={startMutation.isPending}
              onClick={() => startMutation.mutate()}
            >
              开始扫描
            </Button>
          )}
          <Button
            size="small"
            icon={<ReloadOutlined />}
            loading={statusQuery.isFetching}
            onClick={() => void statusQuery.refetch()}
          >
            刷新
          </Button>
          {data && (
            <Button
              size="small"
              icon={<CopyOutlined />}
              onClick={() => copyText("JSON", JSON.stringify(data, null, 2))}
            >
              JSON
            </Button>
          )}
        </Space>
      </div>

      <div className="flex flex-wrap items-center justify-between gap-2">
        <Space size={8} wrap>
          <Switch size="small" checked={hideUnnamed} onChange={setHideUnnamed} />
          <Typography.Text className="text-xs">
            隐藏未命名设备{hiddenUnnamedCount > 0 ? `（已隐藏 ${hiddenUnnamedCount} 个）` : ""}
          </Typography.Text>
        </Space>
        <Input.Search
          allowClear
          size="small"
          placeholder="筛选名称 / MAC / 类型"
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          className={isMobile ? "!w-full" : "!w-56"}
        />
      </div>

      {data && (
        <div className="flex flex-wrap items-center gap-1.5 text-xs">
          <Tag color={data.bluetoothEnabled ? "green" : "default"} className="!m-0">
            蓝牙 {data.bluetoothEnabled ? "已开启" : "已关闭"}
          </Tag>
          <Tag color={data.scanPermissionGranted ? "blue" : "red"} className="!m-0">
            扫描权限 {data.scanPermissionGranted ? "正常" : "缺失"}
          </Tag>
          <Tag className="!m-0">已连接 {data.connectedCount}</Tag>
          <Tag className="!m-0">
            发现 {discoveredList.length}/{data.discoveredCount}
          </Tag>
          <Tag className="!m-0">已配对 {data.bondedCount}</Tag>
        </div>
      )}

      {data?.scanning && (
        <Progress
          percent={progressPercent}
          size="small"
          status="active"
          format={() =>
            `${Math.round(data.elapsedMs / 1000)}s / ${Math.round(data.durationMs / 1000)}s`
          }
        />
      )}

      {data?.error && <Alert type="warning" showIcon title={data.error} />}

      <Collapse
        size="small"
        defaultActiveKey={["connected", "discovered", "bonded"]}
        items={[
          ...(connectedList.length > 0
            ? [
                {
                  key: "connected",
                  label: `当前已连接 (${connectedList.length})`,
                  children: (
                    <BluetoothDeviceList
                      items={connectedList}
                      isMobile={isMobile}
                      pageSize={20}
                      onCopy={copyText}
                    />
                  ),
                },
              ]
            : []),
          {
            key: "discovered",
            label: `主动扫描发现 (${discoveredList.length}/${data?.discoveredCount ?? 0})`,
            children: (
              <BluetoothDeviceList
                items={discoveredList}
                isMobile={isMobile}
                pageSize={15}
                onCopy={copyText}
              />
            ),
          },
          {
            key: "bonded",
            label: `系统已配对 (${bondedList.length})`,
            children: (
              <BluetoothDeviceList
                items={bondedList}
                isMobile={isMobile}
                pageSize={15}
                onCopy={copyText}
              />
            ),
          },
        ]}
      />
    </div>
  )
}

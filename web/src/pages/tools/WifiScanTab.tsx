import { useEffect, useMemo, useRef, useState } from "react"
import { Alert, App as AntdApp, Button, Input, Segmented, Space, Spin, Tag } from "antd"
import { CopyOutlined, ReloadOutlined, WifiOutlined } from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { copyCodeText } from "@/components/codeTextUtils"
import { debugApi } from "@/core/api/endpoints"
import type { WifiScanData } from "@/core/api/toolsTypes"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { useAppStore } from "@/core/store/app"
import {
  formatCacheAge,
  groupWifiByRadio,
  groupWifiBySsid,
  type WifiBandFilter,
  type WifiGroupMode,
} from "./toolHelpers"
import { WifiScanViews } from "./WifiScanViews"

const GROUP_OPTIONS: { label: string; value: WifiGroupMode }[] = [
  { label: "按 SSID", value: "ssid" },
  { label: "按路由器", value: "radio" },
  { label: "平铺", value: "flat" },
]

const BAND_OPTIONS: { label: string; value: WifiBandFilter }[] = [
  { label: "全部频段", value: "all" },
  { label: "2.4G", value: "2.4G" },
  { label: "5G", value: "5G" },
]

export function WifiScanTab() {
  const { message } = AntdApp.useApp()
  const isMobile = useIsMobile()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const [data, setData] = useState<WifiScanData | null>(null)
  const [keyword, setKeyword] = useState("")
  const [groupMode, setGroupMode] = useState<WifiGroupMode>("ssid")
  const [bandFilter, setBandFilter] = useState<WifiBandFilter>("all")
  const reqIdRef = useRef(0)

  const scanMutation = useMutation({
    mutationFn: async (refresh: boolean) => {
      const reqId = ++reqIdRef.current
      const res = await debugApi.scanWifi({ refresh })
      return { reqId, res }
    },
    onSuccess: ({ reqId, res }) => {
      if (reqId === reqIdRef.current) setData(res)
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "Wi-Fi 扫描失败"),
  })

  // 鉴权就绪后自动读取系统缓存，免额外点击且不消耗系统主动扫描配额
  useEffect(() => {
    if (!token || authRequired) return
    scanMutation.mutate(false)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [token, authRequired])

  const filtered = useMemo(() => {
    const q = keyword.trim().toLowerCase()
    return (data?.items ?? []).filter((item) => {
      if (bandFilter !== "all" && item.band !== bandFilter) return false
      if (!q) return true
      return (
        (item.ssid?.toLowerCase().includes(q) ?? false) ||
        item.bssid.toLowerCase().includes(q) ||
        item.band.toLowerCase().includes(q) ||
        item.security.toLowerCase().includes(q) ||
        (item.channel != null && `ch${item.channel}`.includes(q))
      )
    })
  }, [data, keyword, bandFilter])

  const groups = useMemo(() => {
    if (groupMode === "ssid") return groupWifiBySsid(filtered)
    if (groupMode === "radio") return groupWifiByRadio(filtered)
    return []
  }, [filtered, groupMode])

  const copyText = async (label: string, text: string) => {
    const ok = await copyCodeText(text)
    if (ok) message.success(`已复制 ${label}`)
    else message.error("复制失败")
  }

  const cacheAge = data ? formatCacheAge(data.scannedAtMs, data.latestSeenAtMs) : null

  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Space wrap size="small">
          <Button
            type="primary"
            size="small"
            icon={<WifiOutlined />}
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
        <Input.Search
          allowClear
          size="small"
          placeholder="筛选 SSID / BSSID / 信道"
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          className={isMobile ? "!w-full" : "!w-56"}
        />
      </div>

      <div className="flex flex-wrap items-center gap-2">
        <Segmented<WifiGroupMode>
          size="small"
          value={groupMode}
          onChange={setGroupMode}
          options={GROUP_OPTIONS}
        />
        <Segmented<WifiBandFilter>
          size="small"
          value={bandFilter}
          onChange={setBandFilter}
          options={BAND_OPTIONS}
        />
      </div>

      {data && (
        <div className="flex flex-wrap items-center gap-1.5 text-xs">
          <Tag color={data.wifiEnabled ? "green" : "default"} className="!m-0">
            Wi-Fi {data.wifiEnabled ? "已开启" : "已关闭"}
          </Tag>
          <Tag color={data.locationPermissionGranted ? "blue" : "red"} className="!m-0">
            定位权限 {data.locationPermissionGranted ? "正常" : "缺失"}
          </Tag>
          <Tag className="!m-0">
            {groupMode === "flat"
              ? `共 ${filtered.length}/${data.count} 个热点`
              : `${groups.length} 组 / ${filtered.length} 个 AP`}
          </Tag>
          {cacheAge && (
            <Tag color="orange" className="!m-0">
              {cacheAge}
            </Tag>
          )}
          <Tag className="!m-0">查询 {new Date(data.scannedAtMs).toLocaleTimeString()}</Tag>
        </div>
      )}

      {data?.note && <Alert type="warning" showIcon title={data.note} />}

      {!data && scanMutation.isPending ? (
        <div className="flex justify-center py-8">
          <Spin />
        </div>
      ) : data ? (
        <WifiScanViews
          isMobile={isMobile}
          groupMode={groupMode}
          groups={groups}
          flatItems={filtered}
          onCopy={(label, text) => void copyText(label, text)}
        />
      ) : null}
    </div>
  )
}

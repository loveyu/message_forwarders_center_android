import { useMemo, useState } from "react"
import { Button, Select, Space, Table, Tag, Typography } from "antd"
import type { ColumnsType } from "antd/es/table"
import { ReloadOutlined } from "@ant-design/icons"
import type { SyncthingDiskChangeEvent, SyncthingFolderConfig } from "@/core/api/syncthingTypes"
import { diskActionInfo, formatShortIso } from "./format"

interface Props {
  changes: SyncthingDiskChangeEvent[]
  folders: SyncthingFolderConfig[]
  loading: boolean
  onRefresh: () => void
}

export function SyncthingChangesTab({ changes, folders, loading, onRefresh }: Props) {
  const [folderFilter, setFolderFilter] = useState<string>("")

  const filtered = useMemo(
    () =>
      folderFilter
        ? changes.filter((ev) => (ev.data.folderID || ev.data.folder) === folderFilter)
        : changes,
    [changes, folderFilter],
  )

  const columns: ColumnsType<SyncthingDiskChangeEvent> = [
    {
      title: "时间",
      dataIndex: "time",
      width: 170,
      render: (t: string) => <span className="mono text-xs">{formatShortIso(t)}</span>,
    },
    {
      title: "操作 / 来源",
      key: "action",
      width: 140,
      render: (_, ev) => {
        const act = diskActionInfo(ev.data.action)
        const isLocal = ev.type.startsWith("Local")
        return (
          <Space size={4}>
            <Tag color={act.color} className="!m-0">
              {act.text}
            </Tag>
            <Tag className="!m-0">{isLocal ? "本地" : "远端"}</Tag>
          </Space>
        )
      },
    },
    {
      title: "所属目录",
      key: "folder",
      width: 180,
      render: (_, ev) => ev.data.label || ev.data.folderID || ev.data.folder || "-",
    },
    {
      title: "相对路径",
      key: "path",
      render: (_, ev) => <Typography.Text className="mono break-all text-xs">{ev.data.path}</Typography.Text>,
    },
    {
      title: "修改设备",
      key: "modifiedBy",
      width: 110,
      render: (_, ev) => <span className="mono text-xs opacity-70">{ev.data.modifiedBy || "-"}</span>,
    },
  ]

  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Select
          allowClear
          placeholder="按同步目录筛选"
          value={folderFilter || undefined}
          onChange={(v) => setFolderFilter(v ?? "")}
          style={{ width: 240 }}
          options={folders.map((f) => ({ value: f.id, label: f.label || f.id }))}
        />
        <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={onRefresh}>
          刷新记录
        </Button>
      </div>
      <Table
        size="small"
        rowKey={(r) => `${r.id}-${r.data.path}`}
        loading={loading}
        dataSource={filtered}
        columns={columns}
        pagination={{ pageSize: 20, showSizeChanger: false }}
        scroll={{ x: 760 }}
        locale={{ emptyText: "暂无近期文件变更记录（仅记录当前运行周期）" }}
      />
    </div>
  )
}

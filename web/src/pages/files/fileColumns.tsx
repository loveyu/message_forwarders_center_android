import {
  DeleteOutlined,
  DownloadOutlined,
  FileOutlined,
  FolderOpenOutlined,
  FolderOutlined,
} from "@ant-design/icons"
import { Button, Popconfirm, Space } from "antd"
import type { ColumnsType } from "antd/es/table"
import type { DebugFileItem } from "@/core/api/files"

export function formatFileBytes(bytes: number): string {
  if (bytes <= 0) return "0 B"
  const units = ["B", "KB", "MB", "GB"]
  let val = bytes
  let idx = 0
  while (val >= 1024 && idx < units.length - 1) {
    val /= 1024
    idx += 1
  }
  return `${val >= 100 || idx === 0 ? val.toFixed(0) : val.toFixed(1)} ${units[idx]}`
}

export function formatFileTime(ms: number): string {
  if (!ms) return "-"
  return new Date(ms).toLocaleString("zh-CN", { hour12: false })
}

export function buildFileTableColumns(opts: {
  onOpenDir: (path: string) => void
  onDownload: (item: DebugFileItem) => void
  onDelete: (item: DebugFileItem) => void
}): ColumnsType<DebugFileItem> {
  return [
    {
      title: "名称",
      dataIndex: "name",
      key: "name",
      render: (name: string, record) => (
        <Space>
          {record.isDirectory ? <FolderOutlined /> : <FileOutlined />}
          {record.isDirectory ? (
            <Button
              type="link"
              size="small"
              className="!p-0"
              onClick={() => opts.onOpenDir(record.path)}
            >
              {name}
            </Button>
          ) : (
            <span>{name}</span>
          )}
        </Space>
      ),
    },
    {
      title: "大小",
      dataIndex: "size",
      key: "size",
      width: 110,
      render: (size: number, record) => (record.isDirectory ? "-" : formatFileBytes(size)),
    },
    {
      title: "修改时间",
      dataIndex: "modifiedMs",
      key: "modifiedMs",
      width: 180,
      render: (ms: number) => formatFileTime(ms),
    },
    {
      title: "操作",
      key: "actions",
      width: 170,
      render: (_, record) => (
        <Space size="small">
          {record.isDirectory ? (
            <Button
              size="small"
              icon={<FolderOpenOutlined />}
              onClick={() => opts.onOpenDir(record.path)}
            >
              打开
            </Button>
          ) : (
            <Button
              size="small"
              icon={<DownloadOutlined />}
              onClick={() => opts.onDownload(record)}
            >
              下载
            </Button>
          )}
          <Popconfirm
            title={`确认删除 ${record.name}？`}
            okText="删除"
            cancelText="取消"
            onConfirm={() => opts.onDelete(record)}
          >
            <Button size="small" danger icon={<DeleteOutlined />} />
          </Popconfirm>
        </Space>
      ),
    },
  ]
}

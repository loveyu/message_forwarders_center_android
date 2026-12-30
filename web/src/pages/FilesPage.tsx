import { useCallback, useRef } from "react"
import { useSearchParams } from "react-router"
import {
  DeleteOutlined,
  DownloadOutlined,
  FileOutlined,
  FolderOpenOutlined,
  FolderOutlined,
  ReloadOutlined,
  UploadOutlined,
} from "@ant-design/icons"
import {
  App as AntdApp,
  Breadcrumb,
  Button,
  Card,
  Popconfirm,
  Segmented,
  Space,
  Table,
  Typography,
} from "antd"
import type { ColumnsType } from "antd/es/table"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import {
  deleteDebugFile,
  downloadDebugFile,
  listDebugFiles,
  uploadDebugFile,
  type DebugFileItem,
} from "@/core/api/files"
import { useAppStore } from "@/core/store/app"

function formatBytes(bytes: number): string {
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

function formatTime(ms: number): string {
  if (!ms) return "-"
  return new Date(ms).toLocaleString("zh-CN", { hour12: false })
}

export default function FilesPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const [searchParams, setSearchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const root = searchParams.get("root")?.trim() || "sdcard"
  const path = searchParams.get("path")?.trim() || ""

  const updateLocation = useCallback(
    (nextRoot: string, nextPath: string) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          if (nextRoot === "sdcard") params.delete("root")
          else params.set("root", nextRoot)
          if (nextPath) params.set("path", nextPath)
          else params.delete("path")
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  const setPath = useCallback((nextPath: string) => updateLocation(root, nextPath), [root, updateLocation])

  const { data, isLoading, isFetching, refetch } = useQuery({
    queryKey: ["debug-files", root, path],
    queryFn: ({ signal }) => listDebugFiles(root, path, signal),
    enabled: Boolean(token) && !authRequired,
    retry: false,
  })

  const uploadMutation = useMutation({
    mutationFn: async (vars: { file: File; targetRoot: string; targetDir: string }) => {
      const targetPath = vars.targetDir ? `${vars.targetDir}/${vars.file.name}` : vars.file.name
      return uploadDebugFile(vars.targetRoot, targetPath, vars.file)
    },
    onSuccess: (res, vars) => {
      message.success(`已上传: ${res.path} (${formatBytes(res.size)})`)
      void queryClient.invalidateQueries({ queryKey: ["debug-files", vars.targetRoot, vars.targetDir] })
    },
    onError: (err: Error) => {
      message.error(err.message || "上传失败")
    },
  })

  const deleteMutation = useMutation({
    mutationFn: (vars: { item: DebugFileItem; targetRoot: string; targetDir: string }) =>
      deleteDebugFile(vars.targetRoot, vars.item.path),
    onSuccess: (_res, vars) => {
      message.success("已删除")
      void queryClient.invalidateQueries({
        queryKey: ["debug-files", vars.targetRoot, vars.targetDir],
      })
    },
    onError: (err: Error) => {
      message.error(err.message || "删除失败")
    },
  })

  const handleDownload = async (item: DebugFileItem) => {
    try {
      await downloadDebugFile(root, item.path, item.name)
    } catch (err) {
      message.error(err instanceof Error ? err.message : "下载失败")
    }
  }

  const segments = path ? path.split("/").filter(Boolean) : []
  const rootOptions = (data?.roots ?? [
    { key: "sdcard", label: "sdcard://mfca", path: "" },
    { key: "data", label: "data:// (filesDir)", path: "" },
    { key: "cache", label: "cache:// (cacheDir)", path: "" },
  ]).map((r) => ({ label: r.label, value: r.key }))

  const columns: ColumnsType<DebugFileItem> = [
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
              onClick={() => setPath(record.path)}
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
      render: (size: number, record) => (record.isDirectory ? "-" : formatBytes(size)),
    },
    {
      title: "修改时间",
      dataIndex: "modifiedMs",
      key: "modifiedMs",
      width: 180,
      render: (ms: number) => formatTime(ms),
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
              onClick={() => setPath(record.path)}
            >
              打开
            </Button>
          ) : (
            <Button
              size="small"
              icon={<DownloadOutlined />}
              onClick={() => void handleDownload(record)}
            >
              下载
            </Button>
          )}
          <Popconfirm
            title={`确认删除 ${record.name}？`}
            okText="删除"
            cancelText="取消"
            onConfirm={() =>
              deleteMutation.mutate({ item: record, targetRoot: root, targetDir: path })
            }
          >
            <Button size="small" danger icon={<DeleteOutlined />} />
          </Popconfirm>
        </Space>
      ),
    },
  ]

  return (
    <Space direction="vertical" size="middle" className="w-full">
      <Card
        size="small"
        extra={
          <Space wrap>
            <input
              ref={fileInputRef}
              type="file"
              className="hidden"
              onChange={(e) => {
                const file = e.target.files?.[0]
                if (file) {
                  uploadMutation.mutate({ file, targetRoot: root, targetDir: path })
                }
                e.target.value = ""
              }}
            />
            <Button
              type="primary"
              icon={<UploadOutlined />}
              loading={uploadMutation.isPending}
              onClick={() => fileInputRef.current?.click()}
            >
              上传到当前目录
            </Button>
            <Button
              icon={<ReloadOutlined />}
              loading={isFetching}
              onClick={() => void refetch()}
            >
              刷新
            </Button>
          </Space>
        }
        title={
          <Segmented
            value={root}
            options={rootOptions}
            onChange={(val) => updateLocation(String(val), "")}
          />
        }
      >
        <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
          <Breadcrumb
            items={[
              {
                title: (
                  <Button type="link" size="small" className="!p-0" onClick={() => setPath("")}>
                    根目录
                  </Button>
                ),
              },
              ...segments.map((seg, i) => {
                const segPath = segments.slice(0, i + 1).join("/")
                return {
                  title: (
                    <Button
                      type="link"
                      size="small"
                      className="!p-0"
                      onClick={() => setPath(segPath)}
                    >
                      {seg}
                    </Button>
                  ),
                }
              }),
            ]}
          />
          {data?.absPath && (
            <Typography.Text type="secondary" className="text-xs break-all">
              {data.absPath}
            </Typography.Text>
          )}
        </div>

        <Table<DebugFileItem>
          rowKey="path"
          size="small"
          loading={isLoading}
          columns={columns}
          dataSource={data?.items ?? []}
          pagination={false}
          locale={{ emptyText: data?.exists === false ? "目录尚不存在（上传文件时会自动创建）" : "空目录" }}
          scroll={{ x: 560 }}
        />
      </Card>
    </Space>
  )
}

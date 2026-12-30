import { Button, Card, Checkbox, Input, Popconfirm, Space, Table, Typography } from "antd"
import { CloudDownloadOutlined, HistoryOutlined, ReloadOutlined } from "@ant-design/icons"
import type { BackupItem } from "@/core/api/types"

function formatTime(ms: number): string {
  return new Date(ms).toLocaleString()
}

interface ConfigSidebarCardsProps {
  downloadUrl: string
  savedConfigUrlHint?: string
  downloadInsecure: boolean
  isConfigBusy: boolean
  downloading: boolean
  restoringFileName?: string
  backups: BackupItem[]
  backupCount: number
  backupsLoading: boolean
  onDownloadUrlChange: (url: string) => void
  onDownloadInsecureChange: (insecure: boolean) => void
  onDownloadApply: () => void
  onRefreshBackups: () => void
  onRestoreBackup: (fileName: string) => void
}

/** 配置页右侧栏：远程 URL 拉取卡片 + 历史配置备份列表卡片。 */
export function ConfigSidebarCards({
  downloadUrl,
  savedConfigUrlHint,
  downloadInsecure,
  isConfigBusy,
  downloading,
  restoringFileName,
  backups,
  backupCount,
  backupsLoading,
  onDownloadUrlChange,
  onDownloadInsecureChange,
  onDownloadApply,
  onRefreshBackups,
  onRestoreBackup,
}: ConfigSidebarCardsProps) {
  return (
    <div className="flex flex-col gap-4">
      <Card size="small" title="从 URL 拉取配置">
        <div className="flex flex-col gap-2">
          <Input
            value={downloadUrl}
            onChange={(e) => onDownloadUrlChange(e.target.value)}
            placeholder={
              savedConfigUrlHint
                ? "留空则使用设备已保存 URL，输入新地址可替换"
                : "https://example.com/config.yaml"
            }
          />
          {savedConfigUrlHint && (
            <Typography.Text type="secondary" className="break-all text-[11px]">
              当前已保存（脱敏展示）：{savedConfigUrlHint}
            </Typography.Text>
          )}
          <div className="flex flex-wrap items-center justify-between gap-2">
            <Checkbox
              checked={downloadInsecure}
              onChange={(e) => onDownloadInsecureChange(e.target.checked)}
            >
              忽略 HTTPS 证书
            </Checkbox>
            <Popconfirm
              title="确认从 URL 下载并热加载覆盖当前设备配置？（将自动备份当前配置）"
              disabled={isConfigBusy}
              onConfirm={onDownloadApply}
            >
              <Button
                type="primary"
                size="small"
                icon={<CloudDownloadOutlined />}
                disabled={isConfigBusy}
                loading={downloading}
              >
                下载并应用
              </Button>
            </Popconfirm>
          </div>
        </div>
      </Card>

      <Card
        size="small"
        title={
          <Space size={6}>
            <HistoryOutlined />
            配置历史备份 ({backupCount})
          </Space>
        }
        extra={
          <Button size="small" type="text" icon={<ReloadOutlined />} onClick={onRefreshBackups} />
        }
      >
        <Table<BackupItem>
          size="small"
          rowKey="fileName"
          loading={backupsLoading}
          dataSource={backups}
          pagination={{ pageSize: 8 }}
          scroll={{ x: 280 }}
          locale={{ emptyText: "暂无备份" }}
          columns={[
            {
              title: "备份文件",
              dataIndex: "displayName",
              render: (v: string, r) => (
                <div className="text-xs">
                  <div className="break-all font-medium">{v}</div>
                  <Typography.Text type="secondary" className="text-[11px]">
                    {formatTime(r.timestampMs)} · {(r.sizeBytes / 1024).toFixed(1)} KB
                  </Typography.Text>
                </div>
              ),
            },
            {
              title: "操作",
              width: 72,
              render: (_, r) => (
                <Popconfirm
                  title={`恢复并热加载 ${r.displayName}？`}
                  disabled={isConfigBusy}
                  onConfirm={() => onRestoreBackup(r.fileName)}
                >
                  <Button
                    size="small"
                    type="link"
                    disabled={isConfigBusy}
                    loading={restoringFileName === r.fileName}
                  >
                    恢复
                  </Button>
                </Popconfirm>
              ),
            },
          ]}
        />
      </Card>
    </div>
  )
}

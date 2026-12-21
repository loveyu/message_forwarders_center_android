import { useMemo } from "react"
import {
  App as AntdApp,
  Button,
  Card,
  Descriptions,
  Popconfirm,
  Space,
  Tag,
  Typography,
} from "antd"
import {
  BugOutlined,
  CodeOutlined,
  CopyOutlined,
  DeleteOutlined,
  FilterOutlined,
} from "@ant-design/icons"
import { CodeBlock } from "@/components/CodeBlock"
import { ResizableDrawer } from "@/components/ResizableDrawer"
import type { CapturedNotificationItem } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import {
  buildCapturedPlainText,
  buildCapturedRecordJson,
  copyToClipboard,
  formatDateTime,
  getCapturedStatusMeta,
} from "./notificationHelpers"

interface CapturedNotificationDetailDrawerProps {
  record: CapturedNotificationItem | null
  deleting?: boolean
  onFilterByApp: (packageName: string) => void
  onTestInRuleLab: (record: CapturedNotificationItem) => void
  onDelete: (id: number) => void
  onClose: () => void
}

export function CapturedNotificationDetailDrawer({
  record,
  deleting = false,
  onFilterByApp,
  onTestInRuleLab,
  onDelete,
  onClose,
}: CapturedNotificationDetailDrawerProps) {
  const { message } = AntdApp.useApp()
  const isMobile = useIsMobile()

  const statusMeta = record ? getCapturedStatusMeta(record.status) : null
  const jsonText = useMemo(() => (record ? buildCapturedRecordJson(record) : ""), [record])

  const handleCopy = async (text: string, label: string) => {
    const ok = await copyToClipboard(text)
    if (ok) {
      message.success(`已复制${label}`)
    } else {
      message.error("复制失败，请手动复制")
    }
  }

  return (
    <ResizableDrawer
      storageKey="fg_captured_notify_drawer_width"
      defaultWidth={640}
      open={Boolean(record)}
      onClose={onClose}
      title={
        record && statusMeta ? (
          <div className="flex flex-col gap-1 pr-2">
            <div className="flex flex-wrap items-center gap-2">
              <span className="font-semibold break-all">{record.appName || record.packageName}</span>
              <Tag color={statusMeta.tagColor} className="!m-0">
                {statusMeta.label}
              </Tag>
            </div>
            <Typography.Text copyable type="secondary" className="mono text-xs font-normal">
              {record.packageName}
            </Typography.Text>
          </div>
        ) : (
          "捕获通知详情"
        )
      }
      extra={
        !isMobile &&
        record && (
          <Space size="small">
            <Button
              size="small"
              icon={<BugOutlined />}
              onClick={() => onTestInRuleLab(record)}
            >
              规则演练
            </Button>
            <Popconfirm
              title="确认删除此捕获通知记录？"
              onConfirm={() => onDelete(record.id)}
            >
              <Button size="small" danger icon={<DeleteOutlined />} loading={deleting}>
                删除
              </Button>
            </Popconfirm>
          </Space>
        )
      }
    >
      {record && statusMeta && (
        <div className="flex flex-col gap-4">
          {isMobile && (
            <Space wrap size="small">
              <Button
                size="small"
                icon={<BugOutlined />}
                onClick={() => onTestInRuleLab(record)}
              >
                规则演练
              </Button>
              <Popconfirm
                title="确认删除此捕获通知记录？"
                onConfirm={() => onDelete(record.id)}
              >
                <Button size="small" danger icon={<DeleteOutlined />} loading={deleting}>
                  删除
                </Button>
              </Popconfirm>
            </Space>
          )}
          <Card
            size="small"
            title="通知内容"
            extra={
              <Space size={4}>
                <Button
                  size="small"
                  type="text"
                  icon={<CopyOutlined />}
                  onClick={() => void handleCopy(buildCapturedPlainText(record), "文本")}
                >
                  复制文本
                </Button>
                <Button
                  size="small"
                  type="text"
                  icon={<CodeOutlined />}
                  onClick={() => void handleCopy(jsonText, "JSON")}
                >
                  复制 JSON
                </Button>
              </Space>
            }
          >
            {record.title && (
              <Typography.Paragraph strong className="!mb-1.5 break-words">
                {record.title}
              </Typography.Paragraph>
            )}
            <Typography.Paragraph className="!mb-0 break-words whitespace-pre-wrap">
              {record.content || <span className="opacity-50">(空内容)</span>}
            </Typography.Paragraph>
          </Card>

          <Card size="small" title="元信息">
            <Descriptions
              column={1}
              size="small"
              bordered
              styles={{
                label: isMobile
                  ? { width: 92, whiteSpace: "normal", wordBreak: "break-word" }
                  : { width: 120, whiteSpace: "nowrap" },
              }}
            >
              <Descriptions.Item label="捕获时间">
                <span className="mono text-xs">{formatDateTime(record.postTime)}</span>
              </Descriptions.Item>
              <Descriptions.Item label="来源应用">
                <Space size={8}>
                  <span className="text-xs font-medium">{record.appName}</span>
                  <Button
                    type="link"
                    size="small"
                    className="!h-auto !p-0 text-xs"
                    icon={<FilterOutlined />}
                    onClick={() => {
                      onFilterByApp(record.packageName)
                      onClose()
                    }}
                  >
                    只看此应用
                  </Button>
                </Space>
              </Descriptions.Item>
              <Descriptions.Item label="应用包名">
                <Typography.Text copyable className="mono text-xs">
                  {record.packageName}
                </Typography.Text>
              </Descriptions.Item>
              <Descriptions.Item label="处理状态">
                <Tag color={statusMeta.tagColor}>{statusMeta.label}</Tag>
                <span className="mono text-xs opacity-65">({record.status})</span>
              </Descriptions.Item>
              <Descriptions.Item label="UniqueId">
                <Typography.Text copyable className="mono text-xs">
                  {record.uniqueId}
                </Typography.Text>
              </Descriptions.Item>
              <Descriptions.Item label="记录 ID / NotifyId">
                <span className="mono text-xs">
                  #{record.id} / {record.notifyId}
                </span>
              </Descriptions.Item>
              {record.iconMd5 && (
                <Descriptions.Item label="图标 MD5">
                  <Typography.Text copyable className="mono text-xs">
                    {record.iconMd5}
                  </Typography.Text>
                </Descriptions.Item>
              )}
            </Descriptions>
          </Card>

          <CodeBlock value={jsonText} language="json" title="JSON 数据" maxHeight="320px" />
        </div>
      )}
    </ResizableDrawer>
  )
}

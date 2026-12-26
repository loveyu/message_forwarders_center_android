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
  CopyOutlined,
  DeleteOutlined,
  FilterOutlined,
  LinkOutlined,
} from "@ant-design/icons"
import { CodeBlock } from "@/components/CodeBlock"
import { CopyableText } from "@/components/CopyableText"
import { ResizableDrawer } from "@/components/ResizableDrawer"
import type { NotifyHistoryItem } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { copyToClipboard, extractUrls, formatDateTime } from "./notificationHelpers"

interface NotifyRecordDetailDrawerProps {
  record: NotifyHistoryItem | null
  deleting?: boolean
  onFilterByRule: (rule: string) => void
  onFilterByOutput: (outputName: string) => void
  onDelete: (id: number) => void
  onClose: () => void
}

export function NotifyRecordDetailDrawer({
  record,
  deleting = false,
  onFilterByRule,
  onFilterByOutput,
  onDelete,
  onClose,
}: NotifyRecordDetailDrawerProps) {
  const { message } = AntdApp.useApp()
  const isMobile = useIsMobile()

  const urls = useMemo(() => (record ? extractUrls(record.content) : []), [record])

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
      storageKey="fg_notify_history_drawer_width"
      defaultWidth={640}
      open={Boolean(record)}
      onClose={onClose}
      title={
        record ? (
          <div className="flex flex-col gap-1 pr-2">
            <div className="font-semibold break-all">{record.title || "(无标题)"}</div>
            <Space size={6} wrap>
              <Tag color="blue" className="!m-0">
                {record.outputName}
              </Tag>
              <Tag className="!m-0">{record.channel}</Tag>
              {record.popup && (
                <Tag color="orange" className="!m-0">
                  弹窗
                </Tag>
              )}
              {record.persistent && (
                <Tag color="purple" className="!m-0">
                  常驻
                </Tag>
              )}
            </Space>
          </div>
        ) : (
          "推送通知详情"
        )
      }
      extra={
        !isMobile &&
        record && (
          <Space size="small">
            <Button
              size="small"
              icon={<CopyOutlined />}
              onClick={() => void handleCopy(record.content, "正文")}
            >
              复制正文
            </Button>
            <Popconfirm
              title="确认删除此推送通知记录？"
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
      {record && (
        <div className="flex flex-col gap-4">
          {isMobile && (
            <Space wrap size="small">
              <Button
                size="small"
                icon={<CopyOutlined />}
                onClick={() => void handleCopy(record.content, "正文")}
              >
                复制正文
              </Button>
              <Popconfirm
                title="确认删除此推送通知记录？"
                onConfirm={() => onDelete(record.id)}
              >
                <Button size="small" danger icon={<DeleteOutlined />} loading={deleting}>
                  删除
                </Button>
              </Popconfirm>
            </Space>
          )}
          <Card size="small" title="通知正文">
            <Typography.Paragraph className="!mb-0 break-words whitespace-pre-wrap">
              {record.content || <span className="opacity-50">(空内容)</span>}
            </Typography.Paragraph>
          </Card>

          {urls.length > 0 && (
            <Card size="small" title={`提取链接 (${urls.length})`}>
              <div className="flex flex-col gap-1.5">
                {urls.map((url) => (
                  <div key={url} className="flex items-center justify-between gap-2">
                    <a
                      href={url}
                      target="_blank"
                      rel="noreferrer"
                      className="mono flex min-w-0 items-center gap-1.5 text-xs break-all"
                    >
                      <LinkOutlined className="shrink-0" />
                      <span>{url}</span>
                    </a>
                    <Button
                      type="text"
                      size="small"
                      icon={<CopyOutlined />}
                      onClick={() => void handleCopy(url, "链接")}
                    />
                  </div>
                ))}
              </div>
            </Card>
          )}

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
              <Descriptions.Item label="发送时间">
                <span className="mono text-xs">{formatDateTime(record.createdAt)}</span>
              </Descriptions.Item>
              <Descriptions.Item label="输出名称">
                <Space size={8}>
                  <span className="mono text-xs">{record.outputName}</span>
                  <Button
                    type="link"
                    size="small"
                    className="!h-auto !p-0 text-xs"
                    icon={<FilterOutlined />}
                    onClick={() => {
                      onFilterByOutput(record.outputName)
                      onClose()
                    }}
                  >
                    只看此输出
                  </Button>
                </Space>
              </Descriptions.Item>
              <Descriptions.Item label="通知渠道">
                <span className="mono text-xs">{record.channel}</span>
              </Descriptions.Item>
              {record.sourceRule && (
                <Descriptions.Item label="来源规则">
                  <Space size={8}>
                    <span className="mono text-xs">{record.sourceRule}</span>
                    <Button
                      type="link"
                      size="small"
                      className="!h-auto !p-0 text-xs"
                      icon={<FilterOutlined />}
                      onClick={() => {
                        onFilterByRule(record.sourceRule!)
                        onClose()
                      }}
                    >
                      只看此规则
                    </Button>
                  </Space>
                </Descriptions.Item>
              )}
              {record.sourceInput && (
                <Descriptions.Item label="来源输入">
                  <span className="mono text-xs">{record.sourceInput}</span>
                </Descriptions.Item>
              )}
              {record.tag && (
                <Descriptions.Item label="Tag">
                  <span className="mono text-xs">{record.tag}</span>
                </Descriptions.Item>
              )}
              {record.group && (
                <Descriptions.Item label="Group">
                  <span className="mono text-xs">{record.group}</span>
                </Descriptions.Item>
              )}
              <Descriptions.Item label="记录 ID / NotifyId">
                <span className="mono text-xs">
                  #{record.id} / {record.notifyId}
                </span>
              </Descriptions.Item>
              {record.iconUrl && (
                <Descriptions.Item label="图标 URL">
                  <CopyableText
                    text={record.iconUrl}
                    className="mono break-all text-xs"
                    label="图标 URL"
                  />
                </Descriptions.Item>
              )}
            </Descriptions>
          </Card>

          {record.rawData && record.rawData.trim() !== "" && (
            <CodeBlock
              value={record.rawData}
              language="auto"
              title="原始数据 (rawData)"
              maxHeight="360px"
            />
          )}
        </div>
      )}
    </ResizableDrawer>
  )
}

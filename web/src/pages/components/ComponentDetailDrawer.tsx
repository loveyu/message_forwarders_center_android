import { useEffect, useMemo, useState } from "react"
import { Alert, Badge, Card, Descriptions, Drawer, Space, Tag, Tooltip, Typography } from "antd"
import { LinkOutlined, RightOutlined } from "@ant-design/icons"
import { CodeBlock } from "@/components/CodeBlock"
import type { ComponentItem, RuleTraceDetail } from "@/core/api/types"
import { useIsMobile } from "@/core/hooks/useIsMobile"
import { ComponentTraceSection } from "./ComponentTraceSection"
import {
  findRelatedComponents,
  getComponentHealth,
  getComponentKey,
  getTypeMeta,
  HEALTH_META,
  parseDetailSections,
} from "./componentHelpers"

const STORAGE_KEY_DRAWER_WIDTH = "fg_components_drawer_width"
const MIN_DRAWER_WIDTH = 520
const MAX_DRAWER_WIDTH = 1800

function getDefaultDrawerWidth(): number {
  if (typeof window === "undefined") return 820
  return Math.max(720, Math.min(Math.round(window.innerWidth * 0.45), 1100))
}

function clampDrawerWidth(width: number): number {
  const maxAllowed =
    typeof window === "undefined"
      ? MAX_DRAWER_WIDTH
      : Math.max(MIN_DRAWER_WIDTH, Math.min(window.innerWidth - 64, MAX_DRAWER_WIDTH))
  return Math.max(MIN_DRAWER_WIDTH, Math.min(Math.round(width), maxAllowed))
}

function readStoredDrawerWidth(): number {
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY_DRAWER_WIDTH)
    const parsed = raw ? Number(raw) : NaN
    if (Number.isFinite(parsed) && parsed >= MIN_DRAWER_WIDTH) {
      return clampDrawerWidth(parsed)
    }
  } catch {
    // 忽略本地存储异常
  }
  return clampDrawerWidth(getDefaultDrawerWidth())
}

interface ComponentDetailDrawerProps {
  item: ComponentItem | null
  allItems: ComponentItem[]
  traceDetail?: RuleTraceDetail | null
  onSelectItem: (id: string) => void
  onClose: () => void
}

export function ComponentDetailDrawer({
  item,
  allItems,
  traceDetail,
  onSelectItem,
  onClose,
}: ComponentDetailDrawerProps) {
  const isMobile = useIsMobile()
  const [drawerWidth, setDrawerWidth] = useState<number>(() => readStoredDrawerWidth())
  const [resizing, setResizing] = useState(false)

  // 拖动结束后持久化宽度
  useEffect(() => {
    if (resizing) return
    try {
      window.localStorage.setItem(STORAGE_KEY_DRAWER_WIDTH, String(drawerWidth))
    } catch {
      // 忽略本地存储异常
    }
  }, [drawerWidth, resizing])

  const resetDrawerWidth = () => {
    setDrawerWidth(clampDrawerWidth(getDefaultDrawerWidth()))
  }

  const sections = useMemo(() => parseDetailSections(item?.details), [item?.details])
  const related = useMemo(
    () => (item ? findRelatedComponents(item, allItems) : []),
    [item, allItems],
  )

  const typeMeta = item ? getTypeMeta(item.type) : null
  const health = item ? getComponentHealth(item) : null
  const healthMeta = health ? HEALTH_META[health] : null

  return (
    <Drawer
      open={Boolean(item)}
      onClose={onClose}
      size={isMobile ? "100%" : drawerWidth}
      resizable={
        isMobile
          ? undefined
          : {
              onResizeStart: () => setResizing(true),
              onResize: (size) => setDrawerWidth(clampDrawerWidth(size)),
              onResizeEnd: () => setResizing(false),
            }
      }
      styles={
        isMobile
          ? undefined
          : {
              dragger: { width: 6 },
            }
      }
      extra={
        !isMobile && (
          <Tooltip title="拖动左边缘可调整抽屉宽度，点击此处恢复默认宽度">
            <button
              type="button"
              onClick={resetDrawerWidth}
              className="mono cursor-pointer rounded border border-black/10 bg-transparent px-2 py-0.5 text-xs text-black/55 transition-colors hover:border-blue-400 hover:text-blue-500 dark:border-white/15 dark:text-white/55"
            >
              {drawerWidth}px
            </button>
          </Tooltip>
        )
      }
      title={
        item && typeMeta && healthMeta ? (
          <div className="space-y-1 pr-2">
            <div className="flex flex-wrap items-center gap-2">
              <Tag color={typeMeta.color} className="!m-0">
                {typeMeta.label}
              </Tag>
              <span className="font-semibold break-all">{item.name}</span>
              <Tag color={healthMeta.tagColor} className="!m-0">
                <Badge status={healthMeta.badgeStatus} text={healthMeta.label} />
              </Tag>
            </div>
            {item.id !== item.name && (
              <Typography.Text copyable type="secondary" className="mono text-xs font-normal">
                {item.id}
              </Typography.Text>
            )}
          </div>
        ) : (
          "组件详情"
        )
      }
    >
      {item && (
        <div className="space-y-4">
          {traceDetail && <ComponentTraceSection item={item} traceDetail={traceDetail} />}

          {item.error && (
            <Alert
              type="error"
              showIcon
              title="组件运行异常"
              description={
                <Typography.Text
                  copyable
                  type="danger"
                  className="mono block whitespace-pre-wrap text-xs"
                >
                  {item.error}
                </Typography.Text>
              }
            />
          )}

          {!item.enabled && item.notEnabledReason && (
            <Alert
              type="warning"
              showIcon
              title="当前条件未满足（未启用）"
              description={<span className="mono text-xs">{item.notEnabledReason}</span>}
            />
          )}

          {item.enabled && !item.running && !item.error && (
            <Alert
              type="warning"
              showIcon
              title="组件已启用但尚未就绪"
              description={
                item.notEnabledReason ? (
                  <span className="mono text-xs">{item.notEnabledReason}</span>
                ) : (
                  "服务可能尚未启动、正在连接或依赖上游链接未连通。"
                )
              }
            />
          )}

          {item.copyableLinks && item.copyableLinks.length > 0 && (
            <Card size="small" title="访问地址">
              <div className="space-y-1.5">
                {item.copyableLinks.map((link) => (
                  <div key={link} className="flex items-center gap-2">
                    <LinkOutlined className="shrink-0 text-black/45 dark:text-white/45" />
                    <Typography.Text copyable className="mono break-all text-xs">
                      {link}
                    </Typography.Text>
                  </div>
                ))}
              </div>
            </Card>
          )}

          {item.upstreamLinks && item.upstreamLinks.length > 0 && (
            <Card size="small" title={`上游链接 (${item.upstreamLinks.length})`}>
              <div className="space-y-2">
                {item.upstreamLinks.map((u) => {
                  const target = allItems.find((c) => c.id === u.linkId && c.type === "LINK")
                  return (
                    <div
                      key={u.linkId}
                      onClick={() => target && onSelectItem(getComponentKey(target))}
                      className={`flex flex-wrap items-center justify-between gap-2 rounded border border-black/10 px-3 py-2 text-xs dark:border-white/10 ${
                        target
                          ? "cursor-pointer transition-colors hover:border-blue-400 hover:bg-blue-50/40 dark:hover:bg-blue-950/30"
                          : ""
                      }`}
                    >
                      <Space size={8}>
                        <Badge status={u.connected ? "success" : "error"} />
                        <span className="mono font-medium">{u.linkId}</span>
                        <Tag className="!m-0">{u.type}</Tag>
                      </Space>
                      <Space size={6}>
                        <Tag color={u.connected ? "success" : "error"} className="!m-0">
                          {u.connected ? "已连接" : "未连接"}
                        </Tag>
                        {!u.networkEnabled && (
                          <Tag color="default" className="!m-0">
                            条件未满足
                          </Tag>
                        )}
                        {target && (
                          <RightOutlined className="text-[10px] text-black/40 dark:text-white/40" />
                        )}
                      </Space>
                    </div>
                  )
                })}
              </div>
            </Card>
          )}

          {sections.map((section, idx) => {
            if (section.kind === "kv" && section.entries) {
              return (
                <Card key={`${section.title}-${idx}`} size="small" title={section.title}>
                  <Descriptions
                    column={1}
                    size="small"
                    bordered
                    styles={{
                      label: isMobile
                        ? { width: 96, whiteSpace: "normal", wordBreak: "break-word" }
                        : { width: 140, whiteSpace: "nowrap" },
                    }}
                  >
                    <Descriptions.Item label="组件 ID">
                      <Typography.Text copyable className="mono text-xs">
                        {item.id}
                      </Typography.Text>
                    </Descriptions.Item>
                    {section.entries.map((entry, eIdx) => (
                      <Descriptions.Item key={`${entry.key}-${eIdx}`} label={entry.key}>
                        <span className="mono break-all whitespace-pre-wrap text-xs">
                          {entry.value || "-"}
                        </span>
                      </Descriptions.Item>
                    ))}
                  </Descriptions>
                </Card>
              )
            }

            return (
              <CodeBlock
                key={`${section.title}-${idx}`}
                value={section.raw}
                language="auto"
                title={section.title}
                showLineNumbers={false}
                maxHeight="300px"
              />
            )
          })}

          {related.length > 0 && (
            <Card size="small" title={`关联组件 (${related.length})`}>
              <div className="space-y-1.5">
                {related.map(({ relation, item: rel }) => {
                  const relType = getTypeMeta(rel.type)
                  const relHealth = HEALTH_META[getComponentHealth(rel)]
                  const relKey = getComponentKey(rel)
                  return (
                    <div
                      key={`${relation}-${relKey}`}
                      onClick={() => onSelectItem(relKey)}
                      className="flex cursor-pointer items-center justify-between gap-2 rounded border border-black/10 px-3 py-1.5 text-xs transition-colors hover:border-blue-400 hover:bg-blue-50/40 dark:border-white/10 dark:hover:bg-blue-950/30"
                    >
                      <Space size={6} className="min-w-0">
                        <Typography.Text type="secondary" className="shrink-0 text-xs">
                          {relation}
                        </Typography.Text>
                        <Tag color={relType.color} className="!m-0 shrink-0">
                          {relType.shortLabel}
                        </Tag>
                        <span className="mono truncate font-medium">{rel.name}</span>
                      </Space>
                      <Space size={6} className="shrink-0">
                        <Badge status={relHealth.badgeStatus} text={relHealth.label} />
                        <RightOutlined className="text-[10px] text-black/40 dark:text-white/40" />
                      </Space>
                    </div>
                  )
                })}
              </div>
            </Card>
          )}
        </div>
      )}
    </Drawer>
  )
}

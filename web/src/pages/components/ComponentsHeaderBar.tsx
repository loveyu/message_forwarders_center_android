import { Button, Segmented, Space, Switch, Tooltip, Typography } from "antd"
import {
  ApartmentOutlined,
  AppstoreOutlined,
  ReloadOutlined,
  UnorderedListOutlined,
  WifiOutlined,
} from "@ant-design/icons"

export type ComponentViewMode = "table" | "cards" | "flow"

interface ComponentsHeaderBarProps {
  filteredCount: number
  totalCount: number
  autoRefresh: boolean
  viewMode: ComponentViewMode
  refreshingNetwork: boolean
  refreshingComponents: boolean
  onToggleAutoRefresh: (checked: boolean) => void
  onChangeViewMode: (mode: ComponentViewMode) => void
  onRefreshNetwork: () => void
  onRefreshComponents: () => void
}

/** 组件页顶部标题与视图/刷新操作栏。 */
export function ComponentsHeaderBar({
  filteredCount,
  totalCount,
  autoRefresh,
  viewMode,
  refreshingNetwork,
  refreshingComponents,
  onToggleAutoRefresh,
  onChangeViewMode,
  onRefreshNetwork,
  onRefreshComponents,
}: ComponentsHeaderBarProps) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-2">
      <div className="flex flex-wrap items-baseline gap-2.5">
        <Typography.Title level={4} className="!mb-0">
          组件状态
        </Typography.Title>
        <Typography.Text type="secondary" className="text-xs">
          显示 {filteredCount} / {totalCount}
        </Typography.Text>
      </div>

      <Space wrap size={8}>
        <Space size={6}>
          <Switch size="small" checked={autoRefresh} onChange={onToggleAutoRefresh} />
          <Typography.Text type="secondary" className="text-xs">
            自动刷新 (5s)
          </Typography.Text>
        </Space>
        <Segmented
          size="small"
          value={viewMode}
          onChange={(v) => onChangeViewMode(v as ComponentViewMode)}
          options={[
            { label: "列表", value: "table", icon: <UnorderedListOutlined /> },
            { label: "分组卡片", value: "cards", icon: <AppstoreOutlined /> },
            { label: "流程图", value: "flow", icon: <ApartmentOutlined /> },
          ]}
        />
        <Tooltip title="触发手机端重新评估网络条件 (when / deny)">
          <Button
            size="small"
            icon={<WifiOutlined />}
            loading={refreshingNetwork}
            onClick={onRefreshNetwork}
          >
            刷新网络
          </Button>
        </Tooltip>
        <Button
          size="small"
          icon={<ReloadOutlined />}
          loading={refreshingComponents}
          onClick={onRefreshComponents}
        >
          刷新
        </Button>
      </Space>
    </div>
  )
}

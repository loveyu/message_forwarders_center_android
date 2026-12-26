import { useMemo, useState } from "react"
import { App as AntdApp, Button, Card, Empty, Space, Table, Tag, Typography } from "antd"
import { CheckOutlined, ThunderboltOutlined } from "@ant-design/icons"
import { debugApi } from "@/core/api/endpoints"
import type { M2mProxiesData, M2mProxyInfo } from "@/core/api/m2mRuntimeTypes"
import { delayColor } from "./format"

interface M2mProxiesTabProps {
  data: M2mProxiesData | null
  loading: boolean
  onRefresh: () => void
}

/** 策略组与代理节点状态 Tab。 */
export function M2mProxiesTab({ data, loading, onRefresh }: M2mProxiesTabProps) {
  const { message } = AntdApp.useApp()
  const [testingName, setTestingName] = useState<string | null>(null)
  const [switchingKey, setSwitchingKey] = useState<string | null>(null)

  const nodeMap = useMemo(() => {
    const map = new Map<string, M2mProxyInfo>()
    for (const p of data?.groups ?? []) map.set(p.name, p)
    for (const p of data?.nodes ?? []) map.set(p.name, p)
    return map
  }, [data])

  const handleTest = async (name: string) => {
    setTestingName(name)
    try {
      const res = await debugApi.testM2mProxyDelay(name)
      message.success(`${name}: ${res.delay} ms`)
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "测速失败")
    } finally {
      setTestingName(null)
    }
  }

  const handleSelect = async (group: string, node: string) => {
    const key = `${group}:${node}`
    setSwitchingKey(key)
    try {
      await debugApi.selectM2mProxy(group, node)
      message.success(`已切换 ${group} → ${node}`)
      onRefresh()
    } catch (err) {
      message.error(err instanceof Error ? err.message : "切换失败")
    } finally {
      setSwitchingKey(null)
    }
  }

  const groups = data?.groups ?? []
  if (!loading && groups.length === 0) {
    return <Empty description="暂无策略组信息" />
  }

  return (
    <div className="flex flex-col gap-3">
      {groups.map((group) => (
        <Card
          key={group.name}
          size="small"
          title={
            <Space wrap size={8}>
              <span>{group.name}</span>
              <Tag>{group.type}</Tag>
              <Typography.Text type="secondary" className="text-xs font-normal">
                当前: {group.now || "-"} · {group.all.length} 项
              </Typography.Text>
            </Space>
          }
          extra={
            <Button
              size="small"
              icon={<ThunderboltOutlined />}
              loading={testingName === group.name}
              onClick={() => handleTest(group.name)}
            >
              测速
            </Button>
          }
        >
          <Table<string>
            size="small"
            rowKey={(name) => `${group.name}:${name}`}
            pagination={false}
            scroll={{ x: "max-content" }}
            dataSource={group.all}
            columns={[
              {
                title: "节点",
                key: "name",
                render: (_, memberName) => {
                  const member = nodeMap.get(memberName)
                  const isCurrent = group.now === memberName
                  return (
                    <Space size={6}>
                      <Typography.Text strong={isCurrent}>{memberName}</Typography.Text>
                      {member?.type && <Tag className="!m-0">{member.type}</Tag>}
                      {isCurrent && (
                        <Tag color="blue" icon={<CheckOutlined />} className="!m-0">
                          当前
                        </Tag>
                      )}
                    </Space>
                  )
                },
              },
              {
                title: "状态 / 延迟",
                key: "delay",
                width: 120,
                render: (_, memberName) => {
                  const member = nodeMap.get(memberName)
                  const alive = member?.alive ?? true
                  const delay = member?.lastDelay ?? null
                  return (
                    <Tag color={delayColor(delay, alive)} className="mono !m-0">
                      {delay != null ? `${delay} ms` : alive ? "-" : "不可用"}
                    </Tag>
                  )
                },
              },
              {
                title: "操作",
                key: "actions",
                width: 160,
                align: "right",
                render: (_, memberName) => {
                  const isCurrent = group.now === memberName
                  return (
                    <Space size={4}>
                      <Button
                        size="small"
                        type="link"
                        loading={testingName === memberName}
                        onClick={() => handleTest(memberName)}
                      >
                        测速
                      </Button>
                      {group.isSelectable && !isCurrent && (
                        <Button
                          size="small"
                          type="link"
                          loading={switchingKey === `${group.name}:${memberName}`}
                          onClick={() => handleSelect(group.name, memberName)}
                        >
                          切换
                        </Button>
                      )}
                    </Space>
                  )
                },
              },
            ]}
          />
        </Card>
      ))}
    </div>
  )
}

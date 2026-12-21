import { useEffect, useState } from "react"
import { Alert, Modal, Select, Space, Spin, Typography } from "antd"
import { debugApi } from "@/core/api/endpoints"
import type { M2mCandidateConfigData } from "@/core/api/m2mRuntimeTypes"
import { formatBytes } from "./format"

interface M2mCandidateYamlModalProps {
  open: boolean
  initialName?: string
  onClose: () => void
}

/** 只读查看某个 m2m 候选配置的缓存 YAML 原文（支持下拉切换其他候选）。 */
export function M2mCandidateYamlModal({
  open,
  initialName,
  onClose,
}: M2mCandidateYamlModalProps) {
  const [candidates, setCandidates] = useState<Array<{ name: string; cached: boolean }>>([])
  const [selectedName, setSelectedName] = useState<string | undefined>(initialName)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [data, setData] = useState<M2mCandidateConfigData | null>(null)

  useEffect(() => {
    if (!open) return
    let cancelled = false
    setSelectedName(initialName)
    debugApi
      .getM2m()
      .then((m2m) => {
        if (cancelled) return
        const list = (m2m.candidates ?? []).map((c) => ({
          name: c.name,
          cached: Boolean(c.configCached),
        }))
        setCandidates(list)
        if (!initialName) {
          setSelectedName(
            m2m.runningCandidateName ?? m2m.activeCandidateName ?? list[0]?.name,
          )
        }
      })
      .catch(() => {
        // 忽略候选列表读取失败，仍尝试读取当前配置
      })
    return () => {
      cancelled = true
    }
  }, [open, initialName])

  useEffect(() => {
    if (!open || !selectedName) return
    let cancelled = false
    setLoading(true)
    setError(null)
    debugApi
      .getM2mCandidateConfig(selectedName)
      .then((res) => {
        if (!cancelled) setData(res)
      })
      .catch((err) => {
        if (!cancelled) {
          setData(null)
          setError(err instanceof Error ? err.message : "读取 YAML 失败")
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false)
      })
    return () => {
      cancelled = true
    }
  }, [open, selectedName])

  return (
    <Modal
      open={open}
      title={
        <Space wrap size={8}>
          <span>配置 YAML 查看</span>
          {candidates.length > 0 && (
            <Select
              size="small"
              style={{ minWidth: 180 }}
              value={selectedName}
              onChange={(val) => setSelectedName(val)}
              options={candidates.map((c) => ({
                value: c.name,
                label: c.cached ? c.name : `${c.name} (未缓存)`,
              }))}
            />
          )}
        </Space>
      }
      onCancel={onClose}
      footer={null}
      width={860}
      destroyOnHidden
    >
      {loading ? (
        <div className="flex h-40 items-center justify-center">
          <Spin />
        </div>
      ) : error ? (
        <Alert type="warning" showIcon message={error} />
      ) : data ? (
        <div className="flex flex-col gap-2">
          <Typography.Text type="secondary" className="block text-xs">
            {data.fileName} · {formatBytes(data.sizeBytes)} · {data.lineCount} 行
            {data.lastUpdatedMs
              ? ` · 更新于 ${new Date(data.lastUpdatedMs).toLocaleString()}`
              : ""}
          </Typography.Text>
          <pre
            className="mono overflow-auto rounded border border-zinc-200 bg-zinc-50 p-3 text-xs leading-relaxed dark:border-zinc-700 dark:bg-zinc-900"
            style={{ maxHeight: "65vh", margin: 0 }}
          >
            {data.content}
          </pre>
        </div>
      ) : null}
    </Modal>
  )
}

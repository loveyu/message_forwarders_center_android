import { useEffect, useState } from "react"
import { Alert, Empty, Modal, Segmented, Select, Space, Spin, Typography } from "antd"
import { debugApi } from "@/core/api/endpoints"
import type { M2mCandidateConfigData } from "@/core/api/m2mRuntimeTypes"
import { useAppStore } from "@/core/store/app"
import { formatBytes } from "./format"

interface M2mCandidateYamlModalProps {
  open: boolean
  initialName?: string
  onClose: () => void
}

type YamlVariant = "source" | "runtime"

const isAbortError = (err: unknown): boolean =>
  err instanceof DOMException && err.name === "AbortError"

/** 只读查看某个 m2m 候选配置的源缓存或运行时 YAML（支持下拉切换其他候选与版本）。 */
export function M2mCandidateYamlModal({
  open,
  initialName,
  onClose,
}: M2mCandidateYamlModalProps) {
  const authRequired = useAppStore((s) => s.authRequired)
  const [candidates, setCandidates] = useState<Array<{ name: string; cached: boolean }>>([])
  const [selectedName, setSelectedName] = useState<string | undefined>(initialName)
  const [candidatesResolved, setCandidatesResolved] = useState(false)
  const [variant, setVariant] = useState<YamlVariant>("source")
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [data, setData] = useState<M2mCandidateConfigData | null>(null)

  useEffect(() => {
    if (!open) {
      setCandidatesResolved(false)
      setData(null)
      setError(null)
      return
    }
    if (authRequired) return
    const ctrl = new AbortController()
    setVariant("source")
    setSelectedName(initialName)
    setCandidatesResolved(Boolean(initialName))
    setData(null)
    setError(null)
    debugApi
      .getM2m({ signal: ctrl.signal })
      .then((m2m) => {
        if (ctrl.signal.aborted) return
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
        setCandidatesResolved(true)
      })
      .catch((err) => {
        if (!isAbortError(err)) {
          // 候选列表读取失败时仍允许后端回退默认候选
          setCandidatesResolved(true)
        }
      })
    return () => {
      ctrl.abort()
    }
  }, [open, initialName, authRequired])

  useEffect(() => {
    if (!open || authRequired || !candidatesResolved) return
    if (!selectedName && candidates.length > 0) return
    const ctrl = new AbortController()
    setLoading(true)
    setError(null)
    debugApi
      .getM2mCandidateConfig(selectedName, { variant, signal: ctrl.signal })
      .then((res) => {
        if (!ctrl.signal.aborted) setData(res)
      })
      .catch((err) => {
        if (!isAbortError(err) && !ctrl.signal.aborted) {
          setData(null)
          setError(err instanceof Error ? err.message : "读取 YAML 失败")
        }
      })
      .finally(() => {
        if (!ctrl.signal.aborted) setLoading(false)
      })
    return () => {
      ctrl.abort()
    }
  }, [open, authRequired, candidatesResolved, selectedName, candidates.length, variant])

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
          <Segmented
            size="small"
            value={variant}
            onChange={(val) => setVariant(val as YamlVariant)}
            options={[
              { label: "源配置", value: "source" },
              { label: "运行时配置", value: "runtime" },
            ]}
          />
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
            {data.variant === "runtime" ? "运行时渲染配置（已脱敏）" : "源缓存配置（已脱敏）"} ·{" "}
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
      ) : (
        <Empty description="暂无可查看的候选配置" image={Empty.PRESENTED_IMAGE_SIMPLE} />
      )}
    </Modal>
  )
}

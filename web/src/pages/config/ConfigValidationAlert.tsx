import { Alert } from "antd"
import { CodeBlock } from "@/components/CodeBlock"
import type { ConfigValidationData } from "@/core/api/types"

interface ConfigValidationAlertProps {
  validation: ConfigValidationData
  onClose: () => void
}

/** 展示配置校验错误、警告及摘要详情。 */
export function ConfigValidationAlert({ validation, onClose }: ConfigValidationAlertProps) {
  return (
    <Alert
      type={validation.valid ? "success" : "error"}
      showIcon
      closable
      onClose={onClose}
      title={
        validation.valid
          ? `配置校验通过${validation.warnings.length ? `（${validation.warnings.length} 条警告）` : ""}`
          : `配置校验失败（${validation.errors.length} 条错误）`
      }
      description={
        <div className="flex flex-col gap-1 text-xs">
          {validation.errors.map((e, i) => (
            <div key={`e-${i}`} className="text-red-500">
              [ERROR] {e}
            </div>
          ))}
          {validation.warnings.map((w, i) => (
            <div key={`w-${i}`} className="text-amber-500">
              [WARN] {w}
            </div>
          ))}
          {validation.summary && (
            <div className="pt-1">
              <CodeBlock
                value={validation.summary}
                language="json"
                title="校验摘要"
                compact
                showLineNumbers={false}
                maxHeight="180px"
              />
            </div>
          )}
        </div>
      }
    />
  )
}

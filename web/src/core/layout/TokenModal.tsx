import { useEffect, useRef, useState } from "react"
import { Alert, Form, Input, Modal, Typography } from "antd"
import { KeyOutlined } from "@ant-design/icons"
import { useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import { useAppStore } from "@/core/store/app"

/** Token 认证弹窗：验证通过后写入持久化状态并刷新全部查询。 */
export function TokenModal() {
  const open = useAppStore((s) => s.authPromptOpen)
  const authRequired = useAppStore((s) => s.authRequired)
  const currentToken = useAppStore((s) => s.token)
  const setToken = useAppStore((s) => s.setToken)
  const setAuthPromptOpen = useAppStore((s) => s.setAuthPromptOpen)
  const queryClient = useQueryClient()

  const [inputToken, setInputToken] = useState(currentToken)
  const [submitting, setSubmitting] = useState(false)
  const [errorMsg, setErrorMsg] = useState<string | null>(null)
  const verifyEpochRef = useRef(0)

  useEffect(() => {
    verifyEpochRef.current += 1
    setSubmitting(false)
    if (open) {
      setInputToken(currentToken)
      setErrorMsg(null)
    }
  }, [open, currentToken])

  const handleConfirm = async () => {
    if (submitting) return
    const trimmed = inputToken.trim()
    if (!trimmed) {
      setErrorMsg("请输入调试 Token")
      return
    }
    const epoch = ++verifyEpochRef.current
    setSubmitting(true)
    setErrorMsg(null)
    try {
      await debugApi.getStatus(trimmed)
      if (verifyEpochRef.current !== epoch) return
      setToken(trimmed)
      await queryClient.invalidateQueries()
    } catch (err) {
      if (verifyEpochRef.current !== epoch) return
      setErrorMsg(err instanceof Error ? err.message : "校验失败")
    } finally {
      if (verifyEpochRef.current === epoch) {
        setSubmitting(false)
      }
    }
  }

  const canDismiss = Boolean(currentToken) && !authRequired && !submitting

  return (
    <Modal
      title={
        <span className="flex items-center gap-2">
          <KeyOutlined />
          连接 FlowGate 远程调试 API
        </span>
      }
      open={open}
      onOk={handleConfirm}
      onCancel={() => {
        if (canDismiss) setAuthPromptOpen(false)
      }}
      okText="验证并连接"
      cancelButtonProps={{
        disabled: submitting,
        style: { display: canDismiss ? undefined : "none" },
      }}
      mask={{ closable: canDismiss }}
      closable={canDismiss}
      keyboard={canDismiss}
      confirmLoading={submitting}
      destroyOnHidden
    >
      <div className="flex flex-col gap-3 pt-2">
        <Typography.Paragraph type="secondary" className="!mb-0">
          请在手机端「设置 → 系统设置 → 远程调试 API」中复制 Token，或直接点击「复制 Web
          链接」在浏览器打开以自动填入。
        </Typography.Paragraph>
        {errorMsg && <Alert type="error" showIcon title={errorMsg} />}
        <Form layout="vertical" onFinish={handleConfirm}>
          <Form.Item label="调试 Token" className="!mb-0">
            <Input.Password
              value={inputToken}
              onChange={(e) => setInputToken(e.target.value)}
              placeholder="粘贴 32 位十六进制 Token"
              autoFocus
              onPressEnter={handleConfirm}
            />
          </Form.Item>
        </Form>
      </div>
    </Modal>
  )
}

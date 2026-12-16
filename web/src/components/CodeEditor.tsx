import { useMemo } from "react"
import CodeMirror from "@uiw/react-codemirror"
import { yaml } from "@codemirror/lang-yaml"
import { json } from "@codemirror/lang-json"
import { oneDark } from "@codemirror/theme-one-dark"
import { useAppStore } from "@/core/store/app"

interface CodeEditorProps {
  value: string
  onChange?: (val: string) => void
  language: "yaml" | "json"
  height?: string
  readOnly?: boolean
  placeholder?: string
}

/** CodeMirror 6 轻量封装，自动跟随全局亮暗主题。 */
export function CodeEditor({
  value,
  onChange,
  language,
  height = "460px",
  readOnly = false,
  placeholder,
}: CodeEditorProps) {
  const resolvedTheme = useAppStore((s) => s.resolvedTheme)
  const extensions = useMemo(() => [language === "yaml" ? yaml() : json()], [language])

  return (
    <div className="overflow-hidden rounded-md border border-black/15 dark:border-white/15">
      <CodeMirror
        value={value}
        height={height}
        theme={resolvedTheme === "dark" ? oneDark : "light"}
        extensions={extensions}
        editable={!readOnly}
        readOnly={readOnly}
        placeholder={placeholder}
        basicSetup={{
          lineNumbers: true,
          foldGutter: true,
          highlightActiveLine: !readOnly,
          tabSize: 2,
        }}
        onChange={(val) => onChange?.(val)}
      />
    </div>
  )
}

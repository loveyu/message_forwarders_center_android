import { EditorView, type Extension } from "@uiw/react-codemirror"
import {
  detectCodeLanguage,
  hasExpandableString,
  tryParseAnyJson,
  tryParseFormUrlEncoded,
  type CodeLanguage,
  type ResolvedCodeLanguage,
} from "./codeFormatters"

export const LANGUAGE_LABELS: Record<ResolvedCodeLanguage, string> = {
  json: "JSON",
  yaml: "YAML",
  form: "FORM",
  text: "TEXT",
}

export interface AnalyzedCodeValue {
  isEmpty: boolean
  isStringInput: boolean
  rawText: string
  prettyJsonText: string
  isValidJson: boolean
  isTruncated: boolean
  isValidForm: boolean
  isStructured: boolean
  parsedData: unknown
  hasExpandable: boolean
  resolvedLang: ResolvedCodeLanguage
}

/** 分析原始内容：识别对象/JSON/截断 JSON 与 HTTP x-www-form-urlencoded 表单数据，并缓存一次 pretty 结果供复用。 */
export function analyzeCodeValue(value: unknown, language: CodeLanguage): AnalyzedCodeValue {
  if (value === null || value === undefined || value === "") {
    return {
      isEmpty: true,
      isStringInput: typeof value === "string",
      rawText: "",
      prettyJsonText: "",
      isValidJson: false,
      isTruncated: false,
      isValidForm: false,
      isStructured: false,
      parsedData: undefined,
      hasExpandable: false,
      resolvedLang: (language === "auto" ? "text" : language) as ResolvedCodeLanguage,
    }
  }

  if (typeof value !== "string") {
    let pretty = ""
    try {
      pretty = JSON.stringify(value, null, 2) ?? ""
    } catch {
      pretty = String(value)
    }
    return {
      isEmpty: false,
      isStringInput: false,
      rawText: "",
      prettyJsonText: pretty,
      isValidJson: true,
      isTruncated: false,
      isValidForm: false,
      isStructured: true,
      parsedData: value,
      hasExpandable: hasExpandableString(value),
      resolvedLang: (language === "auto" ? "json" : language) as ResolvedCodeLanguage,
    }
  }

  const parsedJson = tryParseAnyJson(value, language !== "json")
  const parsedForm =
    !parsedJson.ok && language === "auto" ? tryParseFormUrlEncoded(value) : { ok: false }
  const isStructured = parsedJson.ok || parsedForm.ok
  const parsedData = parsedJson.ok ? parsedJson.value : parsedForm.value
  const resolvedLang: ResolvedCodeLanguage =
    language === "auto"
      ? parsedJson.ok
        ? "json"
        : parsedForm.ok
          ? "form"
          : detectCodeLanguage(value, true)
      : language

  return {
    isEmpty: false,
    isStringInput: true,
    rawText: value,
    prettyJsonText: parsedJson.ok ? (JSON.stringify(parsedJson.value, null, 2) ?? "") : "",
    isValidJson: parsedJson.ok,
    isTruncated: Boolean(parsedJson.truncated || parsedForm.truncated),
    isValidForm: parsedForm.ok,
    isStructured,
    parsedData,
    hasExpandable: isStructured ? hasExpandableString(parsedData) : false,
    resolvedLang,
  }
}

export function buildViewerTheme(compact: boolean, wordWrap: boolean): Extension {
  return EditorView.theme({
    "&": {
      fontSize: compact ? "11.5px" : "12px",
      backgroundColor: "transparent",
    },
    "&.cm-focused": {
      outline: "none",
    },
    ".cm-scroller": {
      fontFamily:
        'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, "Liberation Mono", monospace',
      lineHeight: compact ? "1.5" : "1.6",
      overflow: "auto",
    },
    ".cm-content": {
      padding: compact ? "6px 0" : "8px 0",
    },
    ".cm-line": {
      padding: "0 10px",
      ...(wordWrap
        ? {
            overflowWrap: "anywhere",
            wordBreak: "break-all",
          }
        : {}),
    },
    ".cm-gutters": {
      borderRight: "1px solid rgba(128, 128, 128, 0.14)",
      backgroundColor: "transparent",
      fontSize: "11px",
      userSelect: "none",
    },
    ".cm-lineNumbers .cm-gutterElement": {
      minWidth: "28px",
      padding: "0 6px 0 8px",
      opacity: 0.55,
    },
    ".cm-foldGutter .cm-gutterElement": {
      padding: "0 4px 0 0",
      opacity: 0.65,
    },
  })
}

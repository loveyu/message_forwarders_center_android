import type { ComponentItem } from "@/core/api/types"

export type ComponentHealth = "error" | "stopped" | "running" | "disabled"

export type HealthFilter = "all" | "running" | "problem" | "error" | "stopped" | "disabled"

export interface ComponentTypeMeta {
  label: string
  shortLabel: string
  color: string
  dotColor: string
  order: number
}

const DEFAULT_TYPE_META: ComponentTypeMeta = {
  label: "未知组件",
  shortLabel: "Other",
  color: "default",
  dotColor: "#8c8c8c",
  order: 99,
}

export const COMPONENT_TYPE_META: Record<string, ComponentTypeMeta> = {
  LINK: {
    label: "Link",
    shortLabel: "Link",
    color: "blue",
    dotColor: "#1677ff",
    order: 0,
  },
  HTTP_INPUT: {
    label: "HTTP Input",
    shortLabel: "HTTP Input",
    color: "cyan",
    dotColor: "#13c2c2",
    order: 1,
  },
  LINK_INPUT: {
    label: "Link Input",
    shortLabel: "Link Input",
    color: "geekblue",
    dotColor: "#2f54eb",
    order: 2,
  },
  SYSTEM_INPUT: {
    label: "系统/通知/动作",
    shortLabel: "System",
    color: "volcano",
    dotColor: "#fa541c",
    order: 3,
  },
  UDP2RAW: {
    label: "UDP2RAW",
    shortLabel: "UDP2RAW",
    color: "purple",
    dotColor: "#722ed1",
    order: 4,
  },
  RULE: {
    label: "Rule",
    shortLabel: "Rule",
    color: "gold",
    dotColor: "#faad14",
    order: 5,
  },
  OUTPUT: {
    label: "Output",
    shortLabel: "Output",
    color: "green",
    dotColor: "#52c41a",
    order: 6,
  },
  QUEUE: {
    label: "Queue",
    shortLabel: "Queue",
    color: "magenta",
    dotColor: "#eb2f96",
    order: 7,
  },
  PLUGIN: {
    label: "原生插件",
    shortLabel: "Plugin",
    color: "lime",
    dotColor: "#a0d911",
    order: 8,
  },
  SCRIPT: {
    label: "脚本规则",
    shortLabel: "Script",
    color: "default",
    dotColor: "#8c8c8c",
    order: 9,
  },
}

export function getComponentKey(item: Pick<ComponentItem, "type" | "id">): string {
  return `${item.type}:${item.id}`
}

export function getTypeMeta(type: string): ComponentTypeMeta {
  return COMPONENT_TYPE_META[type] ?? { ...DEFAULT_TYPE_META, label: type, shortLabel: type }
}

/** 推导组件单一健康状态，避免“禁用 + 已停止”双标签语义混淆。 */
export function getComponentHealth(item: ComponentItem): ComponentHealth {
  if (item.error) return "error"
  if (!item.enabled) return "disabled"
  if (item.running) return "running"
  return "stopped"
}

export const HEALTH_META: Record<
  ComponentHealth,
  { label: string; tagColor: string; badgeStatus: "success" | "error" | "warning" | "default" }
> = {
  running: { label: "运行中", tagColor: "success", badgeStatus: "success" },
  error: { label: "异常", tagColor: "error", badgeStatus: "error" },
  stopped: { label: "未就绪", tagColor: "warning", badgeStatus: "warning" },
  disabled: { label: "未启用", tagColor: "default", badgeStatus: "default" },
}

export function matchesHealthFilter(item: ComponentItem, filter: HealthFilter): boolean {
  if (filter === "all") return true
  const health = getComponentHealth(item)
  if (filter === "problem") return health === "error" || health === "stopped"
  return health === filter
}

/** 解析 details 首段中的基础键值对（单行 `Key: Value`），遇到空行即止。 */
export function parsePrimaryFields(details?: string): Record<string, string> {
  if (!details) return {}
  const result: Record<string, string> = {}
  const lines = details.split("\n")
  let currentKey: string | null = null

  for (const rawLine of lines) {
    const line = rawLine.trim()
    if (!line) break
    if (line.startsWith("⚠")) continue
    const idx = line.indexOf(":")
    if (idx > 0) {
      const key = line.slice(0, idx).trim()
      const value = line.slice(idx + 1).trim()
      // 排除 URL 中的冒号（如 http://...）
      if (key && !key.includes("/") && !key.includes(" ")) {
        currentKey = key
        result[key] = value
        continue
      }
      if (
        key === "Shared Server" ||
        key === "Listen Host" ||
        key === "Allow IPs" ||
        key === "Deny IPs" ||
        key === "GUI Port" ||
        key === "Default Interval" ||
        key === "Listener Connected"
      ) {
        currentKey = key
        result[key] = value
        continue
      }
    }
    // 处理如 Addresses:\nhttp://... 的续行
    if (currentKey && !result[currentKey]) {
      result[currentKey] = line
    }
  }
  return result
}

export interface ComponentSummary {
  badges: string[]
  primaryText: string
  secondaryText?: string
}

/** 从组件原始字段提炼高信息密度摘要，用于表格与卡片展示。 */
export function extractComponentSummary(item: ComponentItem): ComponentSummary {
  const fields = parsePrimaryFields(item.details)
  const badges: string[] = []
  let primaryText = ""
  let secondaryText: string | undefined

  switch (item.type) {
    case "LINK": {
      if (fields.Type) badges.push(fields.Type)
      primaryText = fields.Host || item.copyableLinks?.[0] || fields.Addresses || fields.DSN || ""
      if (fields.DNS) secondaryText = `DNS ${fields.DNS}`
      break
    }
    case "HTTP_INPUT": {
      if (fields.Methods) badges.push(fields.Methods)
      if (fields.Auth) badges.push(`Auth: ${fields.Auth}`)
      primaryText = fields.Paths || item.copyableLinks?.[0] || ""
      if (fields["Shared Server"]) {
        secondaryText = `Server: ${fields["Shared Server"]}`
      } else if (fields["Listen Host"]) {
        secondaryText = `Listen: ${fields["Listen Host"]}`
      }
      break
    }
    case "LINK_INPUT": {
      if (fields.Link) badges.push(fields.Link)
      if (fields.Role) badges.push(fields.Role)
      primaryText = fields.Topic || fields.Topics || ""
      break
    }
    case "UDP2RAW": {
      if (fields.Type) badges.push(fields.Type)
      primaryText =
        fields.Listen || fields.Address || fields.Host || item.details?.split("\n")[0] || ""
      break
    }
    case "RULE": {
      if (fields.Steps) badges.push(`${fields.Steps} 步`)
      const from = fields.From
      const outputs = fields.Outputs
      if (from && outputs) {
        primaryText = `${from} → ${outputs}`
      } else if (from) {
        primaryText = `From: ${from}`
      } else if (outputs) {
        primaryText = `To: ${outputs}`
      }
      break
    }
    case "OUTPUT": {
      if (fields.Type) badges.push(fields.Type.replace(/ Output$/, ""))
      if (fields.Method) badges.push(fields.Method)
      if (fields.Queue) badges.push(`Queue: ${fields.Queue}`)
      primaryText =
        fields.URL || fields.Topic || fields.Path || fields.Channel || fields.Links || fields.Link || ""
      if (item.upstreamLinks && item.upstreamLinks.length > 0) {
        const connected = item.upstreamLinks.filter((u) => u.connected).length
        secondaryText = `上游 ${connected}/${item.upstreamLinks.length} 已连`
      } else if (fields.File) {
        secondaryText = fields.File
      }
      break
    }
    case "SYSTEM_INPUT": {
      if (fields.Type) badges.push(fields.Type)
      if (fields.Targets) {
        primaryText = `目标 ${fields.Targets}`
      } else if (fields.Collectors) {
        primaryText = fields.Collectors
      } else if (fields.Device) {
        primaryText = `设备 ${fields.Device}`
      } else if (fields["Listener Connected"] != null) {
        primaryText = fields["Listener Connected"] === "true" ? "通知监听已连接" : "通知监听未连接"
      } else {
        primaryText = fields.Type || ""
      }
      if (fields.Interval) secondaryText = `巡检间隔 ${fields.Interval}`
      else if (fields["Default Interval"]) secondaryText = `默认间隔 ${fields["Default Interval"]}`
      break
    }
    case "PLUGIN": {
      if (fields.Type === "syncthing") {
        if (fields.Mode) badges.push(fields.Mode)
        if (fields.Version) badges.push(fields.Version)
        primaryText = fields["GUI Port"] ? `GUI :${fields["GUI Port"]}` : "Syncthing 核心插件"
      } else {
        if (fields.Direction) badges.push(fields.Direction)
        if (fields.Capabilities) badges.push(fields.Capabilities)
        primaryText = fields.Bound ? `绑定: ${fields.Bound}` : fields.Installed || ""
      }
      break
    }
    case "QUEUE": {
      if (fields.Type) badges.push(fields.Type.replace(/ Queue$/, ""))
      primaryText = fields.Pending ? `待处理 ${fields.Pending}` : fields.Size || ""
      break
    }
    default: {
      primaryText = item.details?.split("\n")[0] || ""
    }
  }

  return {
    badges,
    primaryText,
    secondaryText,
  }
}

export interface DetailSection {
  title: string
  kind: "kv" | "step" | "network" | "tls" | "text"
  entries?: Array<{ key: string; value: string }>
  raw: string
}

/** 将多行 details 按语义段落拆分，供详情抽屉分区渲染。 */
export function parseDetailSections(details?: string): DetailSection[] {
  if (!details?.trim()) return []
  const blocks = details
    .trim()
    .split(/\n{2,}/)
    .map((b) => b.trim())
    .filter(Boolean)

  return blocks.map((block, index) => {
    const lines = block.split("\n")
    const first = lines[0]?.trim() ?? ""

    if (/^(Step|On Error)\s+\d+:/.test(first)) {
      return {
        title: first.replace(/:$/, ""),
        kind: "step",
        raw: lines.slice(1).join("\n").trim() || block,
      }
    }

    if (first === "TLS Info:" || first.startsWith("TLS Info")) {
      return {
        title: "TLS 证书与协议",
        kind: "tls",
        raw: lines.slice(1).join("\n").trim() || block,
      }
    }

    if (
      first.startsWith("Network:") ||
      first.startsWith("Link Conditions:") ||
      first.startsWith("When:") ||
      first.startsWith("Deny:")
    ) {
      const contentLines = first === "Link Conditions:" ? lines.slice(1) : lines
      return {
        title: first === "Link Conditions:" ? "上游链接网络条件" : "网络条件评估",
        kind: "network",
        raw: contentLines.join("\n").trim(),
      }
    }

    if (index === 0) {
      const entries: Array<{ key: string; value: string }> = []
      for (const rawLine of lines) {
        const line = rawLine.trim()
        if (!line) continue
        if (line.startsWith("⚠")) {
          entries.push({ key: "提示", value: line })
          continue
        }
        const colonIdx = line.indexOf(":")
        const maybeKey = colonIdx > 0 ? line.slice(0, colonIdx).trim() : ""
        const maybeVal = colonIdx > 0 ? line.slice(colonIdx + 1).trim() : ""
        if (maybeKey && !maybeKey.includes("/") && !/^https?$/i.test(maybeKey)) {
          entries.push({ key: maybeKey, value: maybeVal })
        } else if (entries.length > 0) {
          const prev = entries[entries.length - 1]
          prev.value = prev.value ? `${prev.value}\n${line}` : line
        } else {
          entries.push({ key: "信息", value: line })
        }
      }
      if (entries.length > 0) {
        return {
          title: "基础信息",
          kind: "kv",
          entries,
          raw: block,
        }
      }
    }

    return {
      title: "补充信息",
      kind: "text",
      raw: block,
    }
  })
}

export interface RelatedComponentRef {
  relation: string
  item: ComponentItem
}

/** 找出与当前组件存在引用关系的组件，支持在抽屉中一键跳转。 */
export function findRelatedComponents(
  item: ComponentItem,
  allItems: ComponentItem[],
): RelatedComponentRef[] {
  const fields = parsePrimaryFields(item.details)
  const seen = new Set<string>([getComponentKey(item)])
  // 已在“上游链接”卡片中单独展示的 Link 不再重复列入关联组件
  for (const upstream of item.upstreamLinks ?? []) {
    seen.add(`LINK:${upstream.linkId}`)
  }
  const results: RelatedComponentRef[] = []

  const addMatches = (relation: string, names: string[], preferredTypes?: string[]) => {
    for (const raw of names) {
      const target = raw.trim()
      if (!target) continue
      const matched = allItems.filter((candidate) => {
        const key = getComponentKey(candidate)
        if (seen.has(key)) return false
        if (preferredTypes && !preferredTypes.includes(candidate.type)) return false
        return (
          candidate.id === target ||
          candidate.name === target ||
          candidate.id === `queue:${target}` ||
          candidate.id.startsWith(`${target}@`)
        )
      })
      for (const m of matched) {
        seen.add(getComponentKey(m))
        results.push({ relation, item: m })
      }
    }
  }

  const splitCsv = (v?: string) => (v ? v.split(",").map((s) => s.trim()).filter(Boolean) : [])

  if (fields["Shared Server"]) {
    addMatches("所属服务", [fields["Shared Server"]], ["LINK"])
  }
  if (fields.Link) {
    addMatches("依赖链接", [fields.Link], ["LINK"])
  }
  if (fields.Links) {
    addMatches("依赖链接", splitCsv(fields.Links), ["LINK"])
  }
  if (fields.From) {
    addMatches("输入源", splitCsv(fields.From), [
      "HTTP_INPUT",
      "LINK_INPUT",
      "UDP2RAW",
      "SYSTEM_INPUT",
    ])
  }
  if (fields.Outputs) {
    addMatches("下游输出", splitCsv(fields.Outputs), ["OUTPUT"])
  }
  if (fields.Queue) {
    addMatches("缓冲队列", [fields.Queue], ["QUEUE"])
  }

  // 反向关联：LINK -> 挂载的输入/输出组件
  if (item.type === "LINK") {
    for (const candidate of allItems) {
      const key = getComponentKey(candidate)
      if (seen.has(key)) continue
      const usedViaUpstream = candidate.upstreamLinks?.some((u) => u.linkId === item.id)
      const usedViaIdSuffix = candidate.id.endsWith(`@${item.id}`)
      if (usedViaUpstream || usedViaIdSuffix) {
        seen.add(key)
        results.push({ relation: "挂载组件", item: candidate })
      }
    }
  }

  // 反向关联：INPUT / OUTPUT -> 引用它的 RULE
  if (
    item.type === "HTTP_INPUT" ||
    item.type === "LINK_INPUT" ||
    item.type === "UDP2RAW" ||
    item.type === "SYSTEM_INPUT" ||
    item.type === "OUTPUT"
  ) {
    const baseName = item.id.includes("@") ? item.id.split("@")[0] : item.name
    for (const candidate of allItems) {
      if (candidate.type !== "RULE") continue
      const key = getComponentKey(candidate)
      if (seen.has(key)) continue
      const cFields = parsePrimaryFields(candidate.details)
      const targets =
        item.type === "OUTPUT" ? splitCsv(cFields.Outputs) : splitCsv(cFields.From)
      if (targets.includes(item.name) || targets.includes(baseName) || targets.includes(item.id)) {
        seen.add(key)
        results.push({ relation: "关联规则", item: candidate })
      }
    }
  }

  // 反向关联：QUEUE -> 使用它的 OUTPUT
  if (item.type === "QUEUE") {
    for (const candidate of allItems) {
      if (candidate.type !== "OUTPUT") continue
      const key = getComponentKey(candidate)
      if (seen.has(key)) continue
      const cFields = parsePrimaryFields(candidate.details)
      if (cFields.Queue === item.name) {
        seen.add(key)
        results.push({ relation: "使用此队列", item: candidate })
      }
    }
  }

  return results
}

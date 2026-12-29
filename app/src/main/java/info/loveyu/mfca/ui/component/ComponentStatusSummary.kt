package info.loveyu.mfca.ui.component

// ── 列表高密度摘要提炼 ──

data class ComponentSummary(
    val badges: List<String>,
    val primaryText: String,
    val secondaryText: String? = null,
)

private val MULTI_WORD_KEYS =
    setOf(
        "Shared Server",
        "Listen Host",
        "Allow IPs",
        "Deny IPs",
        "Listener Connected",
        "Extract Icon",
        "History Limit",
        "WiFi Groups",
        "Portal Only",
        "Remote Cached",
        "Config URL",
        "Plugin URL",
        "Content URL",
        "GUI Port",
        "Default Interval",
    )

/** 解析 details 首段中的基础键值对（单行 `Key: Value`），遇到空行即止。 */
fun parsePrimaryFields(details: String): Map<String, String> {
    if (details.isBlank()) return emptyMap()
    val result = linkedMapOf<String, String>()
    var currentKey: String? = null

    for (rawLine in details.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty()) break
        if (line.startsWith("⚠")) continue
        val idx = line.indexOf(':')
        if (idx > 0) {
            val key = line.slice(0 until idx).trim()
            val value = line.substring(idx + 1).trim()
            if (
                key.isNotEmpty() &&
                    !key.contains('/') &&
                    (!key.contains(' ') || key in MULTI_WORD_KEYS)
            ) {
                currentKey = key
                result[key] = value
                continue
            }
        }
        if (currentKey != null && result[currentKey].isNullOrEmpty()) {
            result[currentKey] = line
        }
    }
    return result
}

/** 从组件原始字段提炼高信息密度摘要，供全部组件紧凑卡片展示。 */
fun extractComponentSummary(item: ComponentStatus): ComponentSummary {
    val fields = parsePrimaryFields(item.details)
    val badges = mutableListOf<String>()
    var primaryText = ""
    var secondaryText: String? = null

    when (item.type) {
        ComponentType.LINK -> {
            fields["Type"]?.takeIf { it.isNotBlank() }?.let(badges::add)
            primaryText =
                fields["Host"]
                    ?: item.copyableLinks.firstOrNull()
                    ?: fields["Addresses"]
                    ?: fields["DSN"]
                    ?: ""
            fields["DNS"]?.takeIf { it.isNotBlank() }?.let { secondaryText = "DNS $it" }
        }
        ComponentType.HTTP_INPUT -> {
            fields["Methods"]?.takeIf { it.isNotBlank() }?.let(badges::add)
            fields["Auth"]?.takeIf { it.isNotBlank() }?.let { badges.add("Auth: $it") }
            primaryText = fields["Paths"] ?: item.copyableLinks.firstOrNull() ?: ""
            secondaryText =
                when {
                    !fields["Shared Server"].isNullOrBlank() -> "Server: ${fields["Shared Server"]}"
                    !fields["Listen Host"].isNullOrBlank() -> "Listen: ${fields["Listen Host"]}"
                    else -> null
                }
        }
        ComponentType.LINK_INPUT -> {
            fields["Link"]?.takeIf { it.isNotBlank() }?.let(badges::add)
            fields["Role"]?.takeIf { it.isNotBlank() }?.let(badges::add)
            primaryText = fields["Topic"] ?: fields["Topics"] ?: ""
        }
        ComponentType.SYSTEM_INPUT -> {
            fields["Type"]?.takeIf { it.isNotBlank() }?.let(badges::add)
            primaryText =
                when {
                    !fields["Targets"].isNullOrBlank() -> "目标 ${fields["Targets"]}"
                    !fields["Collectors"].isNullOrBlank() -> fields["Collectors"]!!
                    !fields["Device"].isNullOrBlank() -> "设备 ${fields["Device"]}"
                    fields["Listener Connected"] != null ->
                        if (fields["Listener Connected"] == "true") "通知监听已连接" else "通知监听未连接"
                    else -> fields["Type"] ?: ""
                }
            fields["Interval"]?.takeIf { it.isNotBlank() }?.let { secondaryText = "巡检间隔 $it" }
                ?: fields["Default Interval"]?.takeIf { it.isNotBlank() }?.let { secondaryText = "默认间隔 $it" }
        }
        ComponentType.UDP2RAW -> {
            badges.add("udp2raw")
            primaryText = fields["Resolved"] ?: fields["DSN"] ?: fields["Args"] ?: ""
        }
        ComponentType.RULE -> {
            fields["Steps"]?.takeIf { it.isNotBlank() }?.let { badges.add("$it 步") }
            val from = fields["From"]
            val outputs = fields["Outputs"]
            primaryText =
                when {
                    !from.isNullOrBlank() && !outputs.isNullOrBlank() -> "$from → $outputs"
                    !from.isNullOrBlank() -> "From: $from"
                    !outputs.isNullOrBlank() -> "To: $outputs"
                    else -> ""
                }
        }
        ComponentType.OUTPUT -> {
            fields["Type"]
                ?.removeSuffix(" Output")
                ?.takeIf { it.isNotBlank() }
                ?.let(badges::add)
            fields["Method"]?.takeIf { it.isNotBlank() }?.let(badges::add)
            fields["Queue"]?.takeIf { it.isNotBlank() }?.let { badges.add("Queue: $it") }
            primaryText =
                fields["URL"]
                    ?: fields["Topic"]
                    ?: fields["Path"]
                    ?: fields["Channel"]
                    ?: fields["Links"]
                    ?: fields["Link"]
                    ?: ""
            secondaryText =
                when {
                    item.upstreamLinks.size == 1 -> {
                        val u = item.upstreamLinks.first()
                        "上游 ${u.linkId} · ${if (u.isConnected) "已连" else "未连"}"
                    }
                    !fields["File"].isNullOrBlank() -> fields["File"]
                    else -> null
                }
        }
        ComponentType.QUEUE -> {
            fields["Type"]
                ?.removeSuffix(" Queue")
                ?.takeIf { it.isNotBlank() }
                ?.let(badges::add)
            primaryText = fields["Pending"]?.let { "待处理 $it" } ?: fields["Size"] ?: ""
        }
        ComponentType.PLUGIN -> {
            if (fields["Type"] == "syncthing") {
                fields["Mode"]?.takeIf { it.isNotBlank() }?.let(badges::add)
                fields["Version"]?.takeIf { it.isNotBlank() }?.let(badges::add)
                primaryText = fields["GUI Port"]?.let { "GUI :$it" } ?: "Syncthing 核心插件"
            } else {
                fields["Direction"]?.takeIf { it.isNotBlank() }?.let(badges::add)
                fields["Capabilities"]?.takeIf { it.isNotBlank() }?.let(badges::add)
                primaryText =
                    fields["Bound"]?.let { "绑定: $it" }
                        ?: fields["Installed"]?.let { "二进制: $it" }
                        ?: ""
                fields["Calls"]?.takeIf { it.isNotBlank() && it != "0" }?.let {
                    secondaryText = "调用 $it"
                }
            }
        }
        ComponentType.SCRIPT -> {
            fields["Source"]?.takeIf { it.isNotBlank() }?.let(badges::add)
            if (fields["Portal Only"] == "true") badges.add("Portal")
            primaryText = fields["Events"]?.let { "事件: $it" } ?: ""
            secondaryText =
                when {
                    !fields["WiFi Groups"].isNullOrBlank() -> "WiFi 组: ${fields["WiFi Groups"]}"
                    !fields["SSIDs"].isNullOrBlank() -> "SSID: ${fields["SSIDs"]}"
                    else -> fields["Size"]?.let { "大小 $it" }
                }
        }
    }

    return ComponentSummary(
        badges = badges.take(3),
        primaryText = primaryText,
        secondaryText = secondaryText,
    )
}

// ── 详情语义分段解析 ──

enum class DetailSectionKind {
    KV,
    STEP,
    NETWORK,
    TLS,
    TEXT,
}

data class DetailKeyValue(val key: String, val value: String)

data class DetailSection(
    val title: String,
    val kind: DetailSectionKind,
    val entries: List<DetailKeyValue> = emptyList(),
    val raw: String,
)

private val STEP_HEADER_REGEX = Regex("""^(Step|On Error)\s+\d+:""")
private val HTTP_SCHEME_REGEX = Regex("""^https?$""", RegexOption.IGNORE_CASE)
private val MULTI_NEWLINE_REGEX = Regex("""\n{2,}""")

/** 将多行 details 按空行语义拆分，供组件详情弹窗分区渲染。 */
fun parseDetailSections(details: String): List<DetailSection> {
    if (details.isBlank()) return emptyList()
    val blocks =
        details
            .trim()
            .split(MULTI_NEWLINE_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    return blocks.mapIndexed { index, block ->
        val lines = block.split("\n")
        val first = lines.firstOrNull()?.trim().orEmpty()

        when {
            STEP_HEADER_REGEX.containsMatchIn(first) ->
                DetailSection(
                    title = first.removeSuffix(":"),
                    kind = DetailSectionKind.STEP,
                    raw = lines.drop(1).joinToString("\n").trim().ifEmpty { block },
                )
            first == "TLS Info:" || first.startsWith("TLS Info") ->
                DetailSection(
                    title = "TLS 证书与协议",
                    kind = DetailSectionKind.TLS,
                    raw = lines.drop(1).joinToString("\n").trim().ifEmpty { block },
                )
            first.startsWith("Network:") ||
                first.startsWith("Link Conditions:") ||
                first.startsWith("Input Conditions:") ||
                first.startsWith("When:") ||
                first.startsWith("Deny:") -> {
                val (title, bodyLines) =
                    when {
                        first == "Link Conditions:" -> "上游链接网络条件" to lines.drop(1)
                        first == "Input Conditions:" -> "输入网络条件" to lines.drop(1)
                        else -> "网络条件评估" to lines
                    }
                DetailSection(
                    title = title,
                    kind = DetailSectionKind.NETWORK,
                    raw = bodyLines.joinToString("\n").trim().ifEmpty { block },
                )
            }
            index == 0 -> parsePrimaryKvSection(lines, block)
            else -> DetailSection(title = "补充信息", kind = DetailSectionKind.TEXT, raw = block)
        }
    }
}

private fun parsePrimaryKvSection(lines: List<String>, rawBlock: String): DetailSection {
    val entries = mutableListOf<DetailKeyValue>()
    for (rawLine in lines) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        if (line.startsWith("⚠")) {
            entries.add(DetailKeyValue("提示", line))
            continue
        }
        val colonIdx = line.indexOf(':')
        val maybeKey = if (colonIdx > 0) line.slice(0 until colonIdx).trim() else ""
        val maybeVal = if (colonIdx > 0) line.substring(colonIdx + 1).trim() else ""
        if (
            maybeKey.isNotEmpty() &&
                !maybeKey.contains('/') &&
                !HTTP_SCHEME_REGEX.matches(maybeKey)
        ) {
            entries.add(DetailKeyValue(maybeKey, maybeVal))
        } else if (entries.isNotEmpty()) {
            val last = entries.removeAt(entries.lastIndex)
            val merged = if (last.value.isNotEmpty()) "${last.value}\n$line" else line
            entries.add(last.copy(value = merged))
        } else {
            entries.add(DetailKeyValue("信息", line))
        }
    }
    return if (entries.isNotEmpty()) {
        DetailSection(
            title = "基础信息",
            kind = DetailSectionKind.KV,
            entries = entries,
            raw = rawBlock,
        )
    } else {
        DetailSection(title = "补充信息", kind = DetailSectionKind.TEXT, raw = rawBlock)
    }
}

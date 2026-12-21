package info.loveyu.mfca.ui.component

/** 与当前组件存在上下游或绑定关系的引用项。 */
data class RelatedComponentRef(
    val relation: String,
    val item: ComponentStatus,
)

/** 找出与当前组件存在上下游或绑定关系的组件，供详情弹窗内一键跳转。 */
fun findRelatedComponents(
    item: ComponentStatus,
    allItems: List<ComponentStatus>,
): List<RelatedComponentRef> {
    if (allItems.isEmpty()) return emptyList()
    val fields = parsePrimaryFields(item.details)
    val seen = hashSetOf(item.key)
    // 已在上游链接区域单独展示的 Link 不重复列入
    item.upstreamLinks.forEach { seen.add("${ComponentType.LINK.name}:${it.linkId}") }

    val results = mutableListOf<RelatedComponentRef>()

    fun splitCsv(value: String?): List<String> =
        value?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    fun addMatches(
        relation: String,
        names: List<String>,
        preferredTypes: Set<ComponentType>? = null,
    ) {
        for (target in names) {
            val matched =
                allItems.filter { candidate ->
                    if (candidate.key in seen) return@filter false
                    if (preferredTypes != null && candidate.type !in preferredTypes) {
                        return@filter false
                    }
                    candidate.id == target ||
                        candidate.name == target ||
                        candidate.id == "queue:$target" ||
                        candidate.id.startsWith("$target@")
                }
            matched.forEach { m ->
                if (seen.add(m.key)) {
                    results.add(RelatedComponentRef(relation = relation, item = m))
                }
            }
        }
    }

    fields["Shared Server"]?.let { addMatches("所属服务", listOf(it), setOf(ComponentType.LINK)) }
    fields["Link"]?.let { addMatches("依赖链接", listOf(it), setOf(ComponentType.LINK)) }
    fields["Links"]?.let { addMatches("依赖链接", splitCsv(it), setOf(ComponentType.LINK)) }
    fields["From"]?.let {
        addMatches(
            "输入源",
            splitCsv(it),
            setOf(
                ComponentType.HTTP_INPUT,
                ComponentType.LINK_INPUT,
                ComponentType.UDP2RAW,
                ComponentType.SYSTEM_INPUT,
            ),
        )
    }
    fields["Outputs"]?.let { addMatches("下游输出", splitCsv(it), setOf(ComponentType.OUTPUT)) }
    fields["Queue"]?.let { addMatches("缓冲队列", listOf(it), setOf(ComponentType.QUEUE)) }
    if (item.type == ComponentType.PLUGIN) {
        val targetTypes =
            if (fields["Direction"] == "Output") {
                setOf(ComponentType.OUTPUT)
            } else {
                setOf(
                    ComponentType.HTTP_INPUT,
                    ComponentType.LINK_INPUT,
                    ComponentType.SYSTEM_INPUT,
                )
            }
        fields["Bound"]?.let { addMatches("绑定组件", splitCsv(it), targetTypes) }
    }

    // 反向关联：LINK -> 挂载的输入/输出组件
    if (item.type == ComponentType.LINK) {
        allItems.forEach { candidate ->
            if (candidate.key in seen) return@forEach
            val usedViaUpstream = candidate.upstreamLinks.any { it.linkId == item.id }
            val usedViaIdSuffix = candidate.id.endsWith("@${item.id}")
            if ((usedViaUpstream || usedViaIdSuffix) && seen.add(candidate.key)) {
                results.add(RelatedComponentRef(relation = "挂载组件", item = candidate))
            }
        }
    }

    // 反向关联：INPUT / OUTPUT -> 引用它的 RULE & 绑定它的 PLUGIN
    if (item.isInput || item.type == ComponentType.OUTPUT) {
        val baseName = if ('@' in item.id) item.id.substringBefore('@') else item.name
        allItems.forEach { candidate ->
            if (candidate.key in seen) return@forEach
            val cFields = parsePrimaryFields(candidate.details)
            when (candidate.type) {
                ComponentType.RULE -> {
                    val targets =
                        if (item.type == ComponentType.OUTPUT) {
                            splitCsv(cFields["Outputs"])
                        } else {
                            splitCsv(cFields["From"])
                        }
                    if (
                        (item.name in targets || baseName in targets || item.id in targets) &&
                            seen.add(candidate.key)
                    ) {
                        results.add(RelatedComponentRef(relation = "关联规则", item = candidate))
                    }
                }
                ComponentType.PLUGIN -> {
                    val expectedDir = if (item.type == ComponentType.OUTPUT) "Output" else "Input"
                    if (cFields["Direction"] == expectedDir) {
                        val bound = splitCsv(cFields["Bound"])
                        if ((item.name in bound || baseName in bound) && seen.add(candidate.key)) {
                            results.add(RelatedComponentRef(relation = "挂载插件", item = candidate))
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    // 反向关联：QUEUE -> 使用它的 OUTPUT
    if (item.type == ComponentType.QUEUE) {
        allItems.forEach { candidate ->
            if (candidate.type != ComponentType.OUTPUT || candidate.key in seen) return@forEach
            val cFields = parsePrimaryFields(candidate.details)
            if (cFields["Queue"] == item.name && seen.add(candidate.key)) {
                results.add(RelatedComponentRef(relation = "使用此队列", item = candidate))
            }
        }
    }

    return results
}

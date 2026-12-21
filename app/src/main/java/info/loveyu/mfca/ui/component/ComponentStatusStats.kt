package info.loveyu.mfca.ui.component

/** 组件全局四态健康汇总。 */
data class ComponentHealthStats(
    val total: Int,
    val running: Int,
    val error: Int,
    val degraded: Int,
    val disabled: Int,
) {
    val problem: Int
        get() = error + degraded
}

/** 逻辑大类维度的组件运行与异常计数汇总。 */
data class CategorySummary(
    val category: ComponentCategory,
    val total: Int,
    val running: Int,
    val error: Int,
    val degraded: Int,
    val disabled: Int,
) {
    val problem: Int
        get() = error + degraded
}

fun computeHealthStats(items: List<ComponentStatus>): ComponentHealthStats {
    var running = 0
    var error = 0
    var degraded = 0
    var disabled = 0
    items.forEach { item ->
        when (item.health) {
            ComponentHealth.RUNNING -> running++
            ComponentHealth.ERROR -> error++
            ComponentHealth.DEGRADED -> degraded++
            ComponentHealth.DISABLED -> disabled++
        }
    }
    return ComponentHealthStats(
        total = items.size,
        running = running,
        error = error,
        degraded = degraded,
        disabled = disabled,
    )
}

fun computeCategorySummaries(items: List<ComponentStatus>): List<CategorySummary> {
    val grouped = items.groupBy { it.category }
    return ComponentCategory.entries.mapNotNull { category ->
        val list = grouped[category].orEmpty()
        if (list.isEmpty()) return@mapNotNull null
        val stats = computeHealthStats(list)
        CategorySummary(
            category = category,
            total = stats.total,
            running = stats.running,
            error = stats.error,
            degraded = stats.degraded,
            disabled = stats.disabled,
        )
    }
}

fun ComponentStatus.matchesHealthFilter(filter: ComponentHealthFilter): Boolean =
    when (filter) {
        ComponentHealthFilter.ALL -> true
        ComponentHealthFilter.RUNNING -> health == ComponentHealth.RUNNING
        ComponentHealthFilter.PROBLEM ->
            health == ComponentHealth.ERROR || health == ComponentHealth.DEGRADED
        ComponentHealthFilter.DISABLED -> health == ComponentHealth.DISABLED
    }

fun ComponentStatus.matchesKeyword(rawKeyword: String): Boolean {
    val kw = rawKeyword.trim().lowercase()
    if (kw.isEmpty()) return true
    return id.lowercase().contains(kw) ||
        name.lowercase().contains(kw) ||
        type.name.lowercase().contains(kw) ||
        getComponentTypeName(type).lowercase().contains(kw) ||
        category.label.lowercase().contains(kw) ||
        details.lowercase().contains(kw) ||
        error?.lowercase()?.contains(kw) == true ||
        notEnabledReason?.lowercase()?.contains(kw) == true
}

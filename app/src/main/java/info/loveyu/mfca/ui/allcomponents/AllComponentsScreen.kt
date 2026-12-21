package info.loveyu.mfca.ui.allcomponents

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.ui.component.ComponentCategory
import info.loveyu.mfca.ui.component.ComponentDetailSheet
import info.loveyu.mfca.ui.component.ComponentHealthFilter
import info.loveyu.mfca.ui.component.ComponentStatus
import info.loveyu.mfca.ui.component.ComponentType
import info.loveyu.mfca.ui.component.computeCategorySummaries
import info.loveyu.mfca.ui.component.computeHealthStats
import info.loveyu.mfca.ui.component.getComponentTypeOrder
import info.loveyu.mfca.ui.component.matchesHealthFilter
import info.loveyu.mfca.ui.component.matchesKeyword
import info.loveyu.mfca.ui.component.rememberComponentDetailNavigator
import info.loveyu.mfca.ui.component.rememberComponentSnapshotState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AllComponentsScreen(
    initialCategory: ComponentCategory? = null,
    initialHealth: ComponentHealthFilter = ComponentHealthFilter.ALL,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val navigator = rememberComponentDetailNavigator()

    var manualRefreshTick by remember { mutableIntStateOf(0) }
    var selectedCategory by remember { mutableStateOf(initialCategory) }
    var selectedHealth by remember { mutableStateOf(initialHealth) }
    var searchVisible by remember { mutableStateOf(false) }
    var keyword by remember { mutableStateOf("") }
    var collapsedTypes by remember { mutableStateOf<Set<ComponentType>>(emptySet()) }

    LaunchedEffect(Unit) { LinkManager.refreshNetworkState() }

    val snapshot =
        rememberComponentSnapshotState(
            includeExtensions = true,
            loadNetworkSubtitle = true,
            manualRefreshTick = manualRefreshTick,
        )
    val allComponents = snapshot.components
    val stats = remember(allComponents) { computeHealthStats(allComponents) }
    val categorySummaries = remember(allComponents) { computeCategorySummaries(allComponents) }

    val filteredComponents =
        remember(allComponents, selectedCategory, selectedHealth, keyword) {
            allComponents.filter { item ->
                (selectedCategory == null || item.category == selectedCategory) &&
                    item.matchesHealthFilter(selectedHealth) &&
                    item.matchesKeyword(keyword)
            }
        }

    val groupedComponents =
        remember(filteredComponents) {
            filteredComponents
                .groupBy { it.type }
                .toList()
                .sortedBy { getComponentTypeOrder(it.first) }
                .map { (type, items) ->
                    type to
                        items.sortedWith(
                            compareBy<ComponentStatus> { it.health.sortOrder }.thenBy { it.name },
                        )
                }
        }

    val hasActiveFilter =
        selectedCategory != null ||
            selectedHealth != ComponentHealthFilter.ALL ||
            keyword.isNotBlank()
    val allGroupTypes = remember(groupedComponents) { groupedComponents.map { it.first }.toSet() }
    val allCollapsed = allGroupTypes.isNotEmpty() && allGroupTypes.all { it in collapsedTypes }

    val selectedComponent =
        remember(navigator.selectedKey, allComponents) {
            val key = navigator.selectedKey ?: return@remember null
            allComponents.find { it.key == key }
        }

    fun clearFilters() {
        selectedCategory = null
        selectedHealth = ComponentHealthFilter.ALL
        keyword = ""
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.all_components_title),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (snapshot.networkSubtitle.isNotBlank()) {
                            Text(
                                text = snapshot.networkSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            searchVisible = !searchVisible
                            if (!searchVisible) keyword = ""
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "搜索组件",
                            tint =
                                if (searchVisible || keyword.isNotBlank()) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                        )
                    }
                    IconButton(
                        onClick = {
                            LinkManager.refreshNetworkState()
                            manualRefreshTick++
                            Toast.makeText(context, "已刷新网络与组件状态", Toast.LENGTH_SHORT).show()
                        },
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新网络与状态")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AnimatedVisibility(visible = searchVisible) {
                ComponentSearchBar(
                    keyword = keyword,
                    onKeywordChange = { keyword = it },
                    onClose = {
                        keyword = ""
                        searchVisible = false
                    },
                )
            }

            if (allComponents.isNotEmpty()) {
                AllComponentsFilterBar(
                    stats = stats,
                    categorySummaries = categorySummaries,
                    selectedHealth = selectedHealth,
                    selectedCategory = selectedCategory,
                    matchedCount = filteredComponents.size,
                    hasActiveFilter = hasActiveFilter,
                    allCollapsed = allCollapsed,
                    groupCount = groupedComponents.size,
                    onSelectHealth = { selectedHealth = it },
                    onSelectCategory = { selectedCategory = it },
                    onClearAll = ::clearFilters,
                    onToggleCollapseAll = {
                        collapsedTypes = if (allCollapsed) emptySet() else allGroupTypes
                    },
                )
            }

            if (allComponents.isEmpty()) {
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(R.string.no_components_configured),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (groupedComponents.isEmpty()) {
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "当前筛选条件下无匹配组件",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (hasActiveFilter) {
                            TextButton(onClick = ::clearFilters) { Text("清空筛选条件") }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    groupedComponents.forEach { (type, components) ->
                        val isCollapsed = type in collapsedTypes
                        item(key = "header-${type.name}") {
                            ComponentGroupHeader(
                                type = type,
                                items = components,
                                collapsed = isCollapsed,
                                onToggleCollapse = {
                                    collapsedTypes =
                                        if (isCollapsed) collapsedTypes - type
                                        else collapsedTypes + type
                                },
                            )
                        }
                        if (!isCollapsed) {
                            items(items = components, key = { it.key }) { component ->
                                ComponentListItem(
                                    component = component,
                                    onClick = { navigator.openRoot(component.key) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (selectedComponent != null) {
        ComponentDetailSheet(
            component = selectedComponent,
            allComponents = allComponents,
            sheetState = sheetState,
            canNavigateBack = navigator.canNavigateBack(allComponents),
            onNavigateBack = { navigator.navigateBack(allComponents) },
            onSelectComponent = { navigator.navigateTo(it) },
            onDismiss = { navigator.dismiss() },
        )
    }
}

package info.loveyu.mfca.m2m.ui

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.core.M2mStateStore
import info.loveyu.mfca.ui.component.copyTextSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 公共的应用包名选择页面组件，供候选分流（可选模式）与全局排除名单（仅多选）复用。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppPackageSelectScreen(
    title: String,
    initialMode: M2mAccessControlMode,
    initialPackages: List<String>,
    showModeSelector: Boolean = true,
    subtitle: String? = null,
    onSave: (M2mAccessControlMode, List<String>) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember { M2mStateStore(context) }
    var mode by remember { mutableStateOf(initialMode) }
    var selectedPackages by remember { mutableStateOf(initialPackages.toSet()) }
    var searchQuery by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(store.getShowSystemApps()) }
    var sortMode by remember { mutableStateOf(store.getAppSortMode()) }
    var apps by remember { mutableStateOf<List<AppItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }

    LaunchedEffect(showSystemApps) {
        store.setShowSystemApps(showSystemApps)
        isLoading = true
        apps = withContext(Dispatchers.IO) { loadApps(context, showSystemApps) }
        isLoading = false
    }

    LaunchedEffect(sortMode) {
        store.setAppSortMode(sortMode)
    }

    val displayApps by remember {
        derivedStateOf {
            when (sortMode) {
                "selected_first" -> apps.sortedByDescending { it.packageName in selectedPackages }
                "unselected_first" -> apps.sortedBy { it.packageName in selectedPackages }
                else -> apps
            }
        }
    }

    val filteredApps =
        remember(displayApps, searchQuery) {
            val q = searchQuery.trim()
            if (q.isBlank()) {
                displayApps
            } else {
                displayApps.filter {
                    it.label.contains(q, ignoreCase = true) ||
                        it.packageName.contains(q, ignoreCase = true)
                }
            }
        }

    var menuExpanded by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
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
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = null)
                    }
                    AppSelectDropdownMenu(
                        expanded = menuExpanded,
                        sortMode = sortMode,
                        onSelectAll = {
                            selectedPackages = filteredApps.map { it.packageName }.toSet()
                        },
                        onSelectNone = { selectedPackages = emptySet() },
                        onInvertSelection = {
                            val allVisible = filteredApps.map { it.packageName }.toSet()
                            selectedPackages =
                                (allVisible - selectedPackages) + (selectedPackages - allVisible)
                        },
                        onImportClipboard = {
                            val cb =
                                context.getSystemService(Context.CLIPBOARD_SERVICE)
                                    as? ClipboardManager
                            val text =
                                runCatching {
                                    cb?.primaryClip
                                        ?.takeIf { it.itemCount > 0 }
                                        ?.getItemAt(0)
                                        ?.coerceToText(context)
                                        ?.toString()
                                }.getOrNull().orEmpty()
                            val imported = text.lines().map { it.trim() }.filter { it.isNotBlank() }
                            selectedPackages = selectedPackages + imported
                            Toast.makeText(
                                    context,
                                    context.getString(R.string.vpn_imported_packages, imported.size),
                                    Toast.LENGTH_SHORT,
                                )
                                .show()
                        },
                        onExportClipboard = {
                            val text = selectedPackages.sorted().joinToString("\n")
                            copyTextSafely(
                                context = context,
                                label = "packages",
                                text = text,
                                successMsg =
                                    context.getString(
                                        R.string.vpn_exported_packages,
                                        selectedPackages.size,
                                    ),
                            )
                        },
                        onToggleSortMode = {
                            sortMode = if (sortMode == "selected_first") null else "selected_first"
                        },
                        onDismissRequest = { menuExpanded = false },
                    )
                    TextButton(onClick = { onSave(mode, selectedPackages.toList().sorted()) }) {
                        Text(stringResource(R.string.vpn_save))
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showModeSelector) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    listOf(
                        M2mAccessControlMode.include to "仅包含",
                        M2mAccessControlMode.exclude to "排除",
                    ).forEach { (m, label) ->
                        FilterChip(
                            selected = mode == m,
                            onClick = { mode = m },
                            label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                            modifier = Modifier.height(32.dp),
                        )
                    }
                }
            }

            // 紧凑搜索框与「系统应用」Chip 等高对齐，释放列表可视空间
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.weight(1f).height(38.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.vpn_search_apps),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                textStyle =
                                    MaterialTheme.typography.bodySmall.copy(
                                        color = MaterialTheme.colorScheme.onSurface,
                                    ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (searchQuery.isNotEmpty()) {
                            IconButton(
                                onClick = { searchQuery = "" },
                                modifier = Modifier.size(24.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Clear,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
                FilterChip(
                    selected = showSystemApps,
                    onClick = { showSystemApps = !showSystemApps },
                    label = { Text("系统应用", style = MaterialTheme.typography.labelMedium) },
                    modifier = Modifier.height(38.dp),
                )
            }

            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            ) {
                Text(
                    text =
                        stringResource(
                            R.string.vpn_selected_count,
                            selectedPackages.size,
                            filteredApps.size,
                        ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(26.dp),
                    onClick = {
                        sortMode = if (sortMode == "selected_first") null else "selected_first"
                    },
                ) {
                    Text(
                        text = if (sortMode == "selected_first") "已选优先 ✓" else "默认排序",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            if (isLoading) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    items(filteredApps, key = { it.packageName }) { app ->
                        AppSelectRow(
                            app = app,
                            isSelected = app.packageName in selectedPackages,
                            onToggle = { checked ->
                                selectedPackages =
                                    if (checked) {
                                        selectedPackages + app.packageName
                                    } else {
                                        selectedPackages - app.packageName
                                    }
                            },
                        )
                    }
                }
            }
        }
    }
}

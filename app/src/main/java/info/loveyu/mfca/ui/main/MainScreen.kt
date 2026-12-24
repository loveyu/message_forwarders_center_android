@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.main

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.ui.allcomponents.AllComponentsActivity
import info.loveyu.mfca.ui.component.ComponentDetailSheet
import info.loveyu.mfca.ui.component.rememberComponentDetailNavigator
import info.loveyu.mfca.ui.component.rememberComponentSnapshotState
import info.loveyu.mfca.ui.log.LogSection
import info.loveyu.mfca.util.Preferences

@Composable
fun MainScreen(
    onStartServer: () -> Unit,
    onStopServer: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val context = LocalContext.current
    val preferences = remember { Preferences(context) }
    val loadedConfig by ForwardService.configFlow.collectAsState()

    val detailSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val navigator = rememberComponentDetailNavigator()
    val listState = rememberLazyListState()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    DisposableEffect(Unit) {
        ForwardService.onStartFailed = { errorMsg ->
            mainHandler.post { Toast.makeText(context, errorMsg, Toast.LENGTH_LONG).show() }
        }
        onDispose { ForwardService.onStartFailed = null }
    }

    LaunchedEffect(navigator.selectedKey) {
        if (navigator.selectedKey != null) {
            LinkManager.refreshNetworkState()
        }
    }

    val snapshot = rememberComponentSnapshotState(includeExtensions = true)
    val allComponents = snapshot.components
    val selectedComponent =
        remember(navigator.selectedKey, allComponents) {
            val key = navigator.selectedKey ?: return@remember null
            allComponents.find { it.key == key }
        }

    Column(
        modifier = Modifier.fillMaxSize().padding(contentPadding).padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MainServiceStatusCard(onStartServer = onStartServer, onStopServer = onStopServer)

        if (snapshot.isServiceRunning || loadedConfig != null || allComponents.isNotEmpty()) {
            MainComponentStatusCard(
                allComponents = allComponents,
                isServiceRunning = snapshot.isServiceRunning,
                onOpenAllComponents = { initialCategory, initialHealth ->
                    context.startActivity(
                        AllComponentsActivity.intent(
                            context = context,
                            initialCategory = initialCategory,
                            initialHealth = initialHealth,
                        ),
                    )
                },
                onOpenComponentDetail = { component -> navigator.openRoot(component.key) },
            )
        }

        LogSection(
            preferences = preferences,
            listState = listState,
            modifier = Modifier.fillMaxWidth().weight(1f).padding(bottom = 10.dp),
        )
    }

    if (selectedComponent != null) {
        ComponentDetailSheet(
            component = selectedComponent,
            allComponents = allComponents,
            sheetState = detailSheetState,
            canNavigateBack = navigator.canNavigateBack(allComponents),
            onNavigateBack = { navigator.navigateBack(allComponents) },
            onSelectComponent = { navigator.navigateTo(it) },
            onDismiss = { navigator.dismiss() },
        )
    }
}

/** 独立订阅 [ForwardService.statsVersion] 的顶部服务状态卡片，隔离收发消息计数更新引起的重组范围。 */
@Composable
private fun MainServiceStatusCard(
    onStartServer: () -> Unit,
    onStopServer: () -> Unit,
) {
    val statsVersion by ForwardService.statsVersion.collectAsState()
    val isRunning = remember(statsVersion) { ForwardService.isRunning }
    val isStarting = remember(statsVersion) { ForwardService.isStarting }
    val receivedCount = remember(statsVersion) { ForwardService.receivedCount }
    val forwardedCount = remember(statsVersion) { ForwardService.forwardedCount }

    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (isStarting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Box(
                        modifier =
                            Modifier
                                .size(10.dp)
                                .background(
                                    color =
                                        if (isRunning) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outline
                                        },
                                    shape = CircleShape,
                                ),
                    )
                }
                Text(
                    text =
                        when {
                            isStarting -> "启动中..."
                            isRunning ->
                                "${stringResource(R.string.status_running)} · R$receivedCount S$forwardedCount"
                            else -> stringResource(R.string.status_stopped)
                        },
                    style =
                        MaterialTheme.typography.titleMedium.copy(
                            fontFeatureSettings = "tnum",
                        ),
                    color =
                        when {
                            isStarting || isRunning -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isStarting) {
                Button(onClick = {}, enabled = false) {
                    Text(stringResource(R.string.start_service))
                }
            } else if (isRunning) {
                OutlinedButton(onClick = onStopServer) {
                    Text(stringResource(R.string.stop_service))
                }
            } else {
                Button(onClick = onStartServer) {
                    Text(stringResource(R.string.start_service))
                }
            }
        }
    }
}

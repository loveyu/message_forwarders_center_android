package info.loveyu.mfca.ui.tools

import androidx.compose.runtime.Composable
import info.loveyu.mfca.ui.syncthing.SyncthingManageScreen

/** Syncthing 独立进程插件完整原生管理入口（兼容 ToolsActivity 路由）。 */
@Composable
internal fun SyncthingToolScreen(
    onBack: () -> Unit,
    initialTab: String? = null,
) {
    SyncthingManageScreen(onBack = onBack, initialTabRaw = initialTab)
}

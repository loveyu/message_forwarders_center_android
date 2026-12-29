package info.loveyu.mfca.ui.main

import android.content.Intent
import android.widget.Toast
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.ui.clipboard.ClipboardHistoryContent
import info.loveyu.mfca.ui.clipboard.ClipboardHistoryTopBar
import info.loveyu.mfca.ui.config.ConfigActivity
import info.loveyu.mfca.ui.m2m.M2mScreen
import info.loveyu.mfca.ui.notification.CapturedNotificationsActivity
import info.loveyu.mfca.ui.notification.NotificationSettingsNavigator
import info.loveyu.mfca.ui.notification.NotifyHistoryContent
import info.loveyu.mfca.ui.notification.NotifyHistoryTopBar
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun MainContent(
    activity: MainActivity,
    pendingNotifyId: MutableIntState,
    pendingHighlight: MutableState<Boolean>,
    pendingTab: MutableState<BottomTab?> = mutableStateOf(null),
    pendingClipboardFilter: MutableState<String?> = mutableStateOf(null),
    pendingClipboardQuery: MutableState<String?> = mutableStateOf(null),
) {
    val preferences = remember { Preferences(activity) }
    var selectedTab by rememberSaveable { mutableStateOf(BottomTab.HOME) }
    var highlightNotifyId by remember { mutableStateOf<Int?>(null) }
    var refreshTrigger by remember { mutableIntStateOf(0) }
    var lastTabClickTime by remember { mutableStateOf(0L) }
    val hasVpnConfig by
        remember { M2mManager.state.map { it.hasVpnConfig }.distinctUntilChanged() }
            .collectAsState(initial = M2mManager.state.value.hasVpnConfig)
    val loadedConfig by ForwardService.configFlow.collectAsState()
    LaunchedEffect(loadedConfig) {
        if (loadedConfig != null) {
            activity.requestMissingConfigPermissions(loadedConfig)
        }
    }
    val tabs =
        remember(hasVpnConfig) {
            buildList {
                add(BottomTab.HOME)
                add(BottomTab.NOTIFY_HISTORY)
                add(BottomTab.CLIPBOARD_HISTORY)
                if (hasVpnConfig) {
                    add(BottomTab.VPN)
                }
            }
        }

    LaunchedEffect(pendingHighlight.value) {
        if (pendingHighlight.value && pendingNotifyId.intValue != -1) {
            highlightNotifyId = pendingNotifyId.intValue
            selectedTab = BottomTab.NOTIFY_HISTORY
            pendingHighlight.value = false
        }
    }

    LaunchedEffect(pendingTab.value, tabs) {
        val requested = pendingTab.value ?: return@LaunchedEffect
        if (requested in tabs) {
            selectedTab = requested
            if (requested != BottomTab.NOTIFY_HISTORY) highlightNotifyId = null
        }
        pendingTab.value = null
    }

    LaunchedEffect(tabs, selectedTab) {
        if (selectedTab !in tabs) {
            selectedTab = BottomTab.HOME
        }
    }

    LaunchedEffect(Unit) {
        LogManager.init(activity, preferences)
        if (!ForwardService.isServiceAlive() && !preferences.hasConfig()) {
            Toast.makeText(activity, R.string.config_not_found, Toast.LENGTH_LONG).show()
            activity.startActivity(Intent(activity, ConfigActivity::class.java))
        }
    }

    var showTabLabel by remember { mutableStateOf(preferences.showTabLabel) }

    LifecycleResumeEffect(Unit) {
        showTabLabel = preferences.showTabLabel
        onPauseOrDispose { }
    }
    var notifyActiveFilterCount by remember { mutableIntStateOf(0) }
    var showNotifyFilterSheet by remember { mutableStateOf(false) }
    var showNotifyClearDialog by remember { mutableStateOf(false) }

    var cleanByTimeTrigger by remember { mutableIntStateOf(0) }
    var cleanPasswordsTrigger by remember { mutableIntStateOf(0) }
    var cleanVerificationCodesTrigger by remember { mutableIntStateOf(0) }

    fun handleTabClick(tab: BottomTab) {
        if (selectedTab == tab) {
            val now = System.currentTimeMillis()
            if (now - lastTabClickTime < 500) {
                refreshTrigger++
                lastTabClickTime = 0L
            } else {
                lastTabClickTime = now
            }
        }
        selectedTab = tab
        if (tab != BottomTab.NOTIFY_HISTORY) highlightNotifyId = null
    }

    Scaffold(
        topBar = {
            when (selectedTab) {
                BottomTab.HOME -> MainTopBar()
                BottomTab.NOTIFY_HISTORY ->
                    NotifyHistoryTopBar(
                        activeFilterCount = notifyActiveFilterCount,
                        onFilterClick = { showNotifyFilterSheet = true },
                        onOpenCaptured = { CapturedNotificationsActivity.start(activity) },
                        onOpenListenerSettings = {
                            NotificationSettingsNavigator.openNotificationListenerSettings(activity)
                        },
                        onOpenSystemSettings = {
                            NotificationSettingsNavigator.openAppNotificationSettings(activity)
                        },
                        onClearClick = { showNotifyClearDialog = true },
                    )
                BottomTab.CLIPBOARD_HISTORY ->
                    ClipboardHistoryTopBar(
                        onCleanByTime = { cleanByTimeTrigger++ },
                        onCleanPasswords = { cleanPasswordsTrigger++ },
                        onCleanVerificationCodes = { cleanVerificationCodesTrigger++ },
                    )
                BottomTab.VPN -> {}
            }
        },
        bottomBar = {
            MainBottomBar(
                tabs = tabs,
                selectedTab = selectedTab,
                showTabLabel = showTabLabel,
                onTabSelected = { handleTabClick(it) },
            )
        },
    ) { innerPadding ->
        when (selectedTab) {
            BottomTab.HOME ->
                MainScreen(
                    onStartServer = {
                        if (!preferences.hasConfig()) {
                            Toast.makeText(activity, R.string.config_not_found, Toast.LENGTH_LONG).show()
                            activity.startActivity(Intent(activity, ConfigActivity::class.java))
                        } else {
                            activity.startServer()
                        }
                    },
                    onStopServer = { activity.stopServer() },
                    contentPadding = innerPadding,
                )

            BottomTab.NOTIFY_HISTORY ->
                NotifyHistoryContent(
                    highlightNotifyId = highlightNotifyId,
                    contentPadding = innerPadding,
                    refreshTrigger = refreshTrigger,
                    showFilterSheet = showNotifyFilterSheet,
                    onDismissFilterSheet = { showNotifyFilterSheet = false },
                    showClearDialog = showNotifyClearDialog,
                    onDismissClearDialog = { showNotifyClearDialog = false },
                    onActiveFilterCountChange = { notifyActiveFilterCount = it },
                )

            BottomTab.CLIPBOARD_HISTORY ->
                ClipboardHistoryContent(
                    contentPadding = innerPadding,
                    refreshTrigger = refreshTrigger,
                    cleanByTimeTrigger = cleanByTimeTrigger,
                    cleanPasswordsTrigger = cleanPasswordsTrigger,
                    cleanVerificationCodesTrigger = cleanVerificationCodesTrigger,
                    onCleanTriggerConsumed = {
                        cleanByTimeTrigger = 0
                        cleanPasswordsTrigger = 0
                        cleanVerificationCodesTrigger = 0
                    },
                    requestedFilter = pendingClipboardFilter.value,
                    onConsumeRequestedFilter = { pendingClipboardFilter.value = null },
                    requestedQuery = pendingClipboardQuery.value,
                    onConsumeRequestedQuery = { pendingClipboardQuery.value = null },
                )

            BottomTab.VPN -> M2mScreen(contentPadding = innerPadding)
        }
    }
}

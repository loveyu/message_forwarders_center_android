package info.loveyu.mfca.ui.config

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.ui.theme.MfcaTheme
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.config.ConfigBackupManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ConfigActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MfcaTheme {
                ConfigScreenContent(onBack = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfigScreenContent(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preferences = remember { Preferences(context) }

    var configUrl by remember { mutableStateOf(preferences.configFilePath) }
    var isLoading by remember { mutableStateOf(false) }
    var showBackupDialog by remember { mutableStateOf(false) }
    var backupList by remember { mutableStateOf<List<ConfigBackupManager.BackupInfo>>(emptyList()) }

    LaunchedEffect(Unit) {
        backupList = withContext(Dispatchers.IO) { ConfigBackupManager.listBackups(context) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.config_management)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            OutlinedTextField(
                value = configUrl,
                onValueChange = {
                    configUrl = it
                    preferences.configFilePath = it
                },
                label = { Text(stringResource(R.string.config_url)) },
                placeholder = { Text(stringResource(R.string.config_url_hint)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !isLoading,
            )

            ConfigActionButtons(
                isLoading = isLoading,
                onDownload = {
                    ConfigScreenActions.downloadConfig(context, scope, preferences, configUrl) {
                        isLoading = it
                    }
                },
                onReload = { ConfigScreenActions.reloadConfig(context, scope, preferences) },
                onShowBackups = {
                    showBackupDialog = true
                    scope.launch {
                        backupList = withContext(Dispatchers.IO) { ConfigBackupManager.listBackups(context) }
                    }
                },
            )

            ConfigOpenEditorButton(
                onOpen = { ConfigScreenActions.openCurrentConfigInEditor(context, scope, preferences) },
            )
        }
    }

    if (showBackupDialog) {
        ConfigBackupDialog(
            backupList = backupList,
            onDismiss = { showBackupDialog = false },
            onOpenFile = { backup -> ConfigScreenActions.openFileWithEditor(context, backup.file) },
            onRestore = { backup -> ConfigScreenActions.restoreBackup(context, scope, preferences, backup) },
            onDelete = { backup ->
                scope.launch {
                    val updated =
                        withContext(Dispatchers.IO) {
                            if (ConfigBackupManager.deleteBackup(backup)) {
                                ConfigBackupManager.listBackups(context)
                            } else {
                                null
                            }
                        }
                    if (updated != null) {
                        backupList = updated
                        LogManager.logInfo("CONFIG", "已删除备份: ${backup.displayName}")
                    }
                }
            },
            onClearAll = {
                scope.launch {
                    backupList =
                        withContext(Dispatchers.IO) {
                            ConfigBackupManager.clearAllBackups(context)
                            ConfigBackupManager.listBackups(context)
                        }
                    LogManager.logInfo("CONFIG", "已清空所有备份")
                }
            },
        )
    }
}

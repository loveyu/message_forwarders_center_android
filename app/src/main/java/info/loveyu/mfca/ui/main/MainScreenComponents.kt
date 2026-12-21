@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.main

import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Handyman
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import info.loveyu.mfca.BuildConfig
import info.loveyu.mfca.R
import info.loveyu.mfca.test.TestHubActivity
import info.loveyu.mfca.ui.config.ConfigActivity
import info.loveyu.mfca.ui.help.HelpActivity
import info.loveyu.mfca.ui.settings.SettingsActivity
import info.loveyu.mfca.ui.tools.ToolsActivity

@Composable
fun MainTopBar() {
    val context = LocalContext.current
    var showOverflowMenu by remember { mutableStateOf(false) }

    TopAppBar(
        title = { Text(stringResource(R.string.app_name)) },
        actions = {
            MainQuickActionsMenu()
            Box {
                IconButton(onClick = { showOverflowMenu = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "菜单",
                    )
                }
                DropdownMenu(
                    expanded = showOverflowMenu,
                    onDismissRequest = { showOverflowMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.config_management)) },
                        leadingIcon = { Icon(Icons.Default.Build, contentDescription = null) },
                        onClick = {
                            showOverflowMenu = false
                            context.startActivity(Intent(context, ConfigActivity::class.java))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.sample_configs)) },
                        leadingIcon = { Icon(Icons.Default.Info, contentDescription = null) },
                        onClick = {
                            showOverflowMenu = false
                            context.startActivity(Intent(context, HelpActivity::class.java))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.tools_hub_menu)) },
                        leadingIcon = { Icon(Icons.Default.Handyman, contentDescription = null) },
                        onClick = {
                            showOverflowMenu = false
                            context.startActivity(Intent(context, ToolsActivity::class.java))
                        },
                    )
                    if (BuildConfig.DEBUG) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.test_hub_menu)) },
                            leadingIcon = {
                                Icon(Icons.Default.Science, contentDescription = null)
                            },
                            onClick = {
                                showOverflowMenu = false
                                context.startActivity(
                                    Intent(context, TestHubActivity::class.java),
                                )
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.system_settings)) },
                        leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        onClick = {
                            showOverflowMenu = false
                            context.startActivity(Intent(context, SettingsActivity::class.java))
                        },
                    )
                }
            }
        },
    )
}

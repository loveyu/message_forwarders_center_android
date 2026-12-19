package info.loveyu.mfca.m2m.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import info.loveyu.mfca.R
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.core.M2mStateStore
import info.loveyu.mfca.ui.theme.MfcaTheme

class M2mAppSelectActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_CANDIDATE_NAME = "candidate_name"
        private const val EXTRA_GLOBAL_EXCLUDE = "global_exclude"

        fun intent(context: Context, candidateName: String): Intent =
            Intent(context, M2mAppSelectActivity::class.java)
                .putExtra(EXTRA_CANDIDATE_NAME, candidateName)

        fun globalExcludeIntent(context: Context): Intent =
            Intent(context, M2mAppSelectActivity::class.java).putExtra(EXTRA_GLOBAL_EXCLUDE, true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val isGlobalExclude = intent.getBooleanExtra(EXTRA_GLOBAL_EXCLUDE, false)
        val store = M2mStateStore(this)

        if (isGlobalExclude) {
            val initialPackages = store.getGlobalExcludePackages()
            setContent {
                MfcaTheme {
                    AppPackageSelectScreen(
                        title = getString(R.string.vpn_global_exclude_packages),
                        initialMode = M2mAccessControlMode.exclude,
                        initialPackages = initialPackages,
                        showModeSelector = false,
                        subtitle = getString(R.string.vpn_global_exclude_packages_desc),
                        onSave = { _, packages ->
                            M2mManager.setGlobalExcludePackages(packages)
                            finish()
                        },
                        onBack = { finish() },
                    )
                }
            }
            return
        }

        val candidateName = intent.getStringExtra(EXTRA_CANDIDATE_NAME) ?: run { finish(); return }
        val candidate =
            M2mManager.state.value.candidates.firstOrNull { it.config.name == candidateName }
        val initialMode =
            store.getAccessControlMode(
                candidateName,
                candidate?.config?.accessControlMode ?: M2mAccessControlMode.acceptAll,
            )
        val initialPackages =
            store.getPackages(candidateName, candidate?.config?.packages ?: emptyList())

        setContent {
            MfcaTheme {
                AppPackageSelectScreen(
                    title = candidateName,
                    initialMode = initialMode,
                    initialPackages = initialPackages,
                    showModeSelector = true,
                    onSave = { mode, packages ->
                        M2mManager.updateAccessControl(candidateName, mode, packages)
                        finish()
                    },
                    onBack = { finish() },
                )
            }
        }
    }
}

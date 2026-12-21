package info.loveyu.mfca.ui.allcomponents

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import info.loveyu.mfca.ui.component.ComponentCategory
import info.loveyu.mfca.ui.component.ComponentHealthFilter
import info.loveyu.mfca.ui.theme.MfcaTheme

class AllComponentsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val initialCategory =
            intent
                ?.getStringExtra(EXTRA_INITIAL_CATEGORY)
                ?.let { runCatching { ComponentCategory.valueOf(it) }.getOrNull() }
        val initialHealth =
            intent
                ?.getStringExtra(EXTRA_INITIAL_HEALTH)
                ?.let { runCatching { ComponentHealthFilter.valueOf(it) }.getOrNull() }
                ?: ComponentHealthFilter.ALL

        setContent {
            MfcaTheme {
                AllComponentsScreen(
                    initialCategory = initialCategory,
                    initialHealth = initialHealth,
                    onBack = ::finish,
                )
            }
        }
    }

    companion object {
        private const val EXTRA_INITIAL_CATEGORY = "extra_initial_category"
        private const val EXTRA_INITIAL_HEALTH = "extra_initial_health"

        /** 创建进入全部组件页的 Intent，可选预置分类或健康状态筛选。 */
        fun intent(
            context: Context,
            initialCategory: ComponentCategory? = null,
            initialHealth: ComponentHealthFilter? = null,
        ): Intent =
            Intent(context, AllComponentsActivity::class.java).apply {
                initialCategory?.let { putExtra(EXTRA_INITIAL_CATEGORY, it.name) }
                initialHealth?.let { putExtra(EXTRA_INITIAL_HEALTH, it.name) }
            }
    }
}

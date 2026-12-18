package info.loveyu.mfca.test.output_plugin

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import info.loveyu.mfca.ui.theme.MfcaTheme

class OutputPluginTestActivity : ComponentActivity() {
    private var testEngine: OutputPluginTestEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val engine = OutputPluginTestEngine(context = applicationContext).also { testEngine = it }
        setContent {
            MfcaTheme {
                OutputPluginTestScreen(onBack = { finish() }, engine = engine)
            }
        }
    }

    override fun onDestroy() {
        testEngine?.engine?.unloadAll()
        testEngine = null
        super.onDestroy()
    }
}

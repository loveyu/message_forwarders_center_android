package info.loveyu.mfca.test.input_plugin

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import info.loveyu.mfca.ui.theme.MfcaTheme

class InputPluginTestActivity : ComponentActivity() {
    private var testEngine: InputPluginTestEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val engine = InputPluginTestEngine(context = applicationContext).also { testEngine = it }
        setContent {
            MfcaTheme {
                InputPluginTestScreen(onBack = { finish() }, engine = engine)
            }
        }
    }

    override fun onDestroy() {
        testEngine?.engine?.unloadAll()
        testEngine = null
        super.onDestroy()
    }
}

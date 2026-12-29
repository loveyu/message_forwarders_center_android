@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.syncthing

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.qrcode.QRCodeReader
import info.loveyu.mfca.syncthing.SyncthingFormatHelper
import info.loveyu.mfca.ui.theme.MfcaTheme
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Syncthing 设备 ID 二维码扫描页（CameraX + ZXing 纯离线本地解码）。 */
class SyncthingQrScanActivity : ComponentActivity() {
    companion object {
        const val EXTRA_SCANNED_ID = "scanned_device_id"
        private const val DECODE_INTERVAL_MS = 150L

        fun createIntent(context: Context): Intent = Intent(context, SyncthingQrScanActivity::class.java)
    }

    private val analyzerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "syncthing-qr-scan") }
    private val resultDelivered = AtomicBoolean(false)
    private val qrReader = QRCodeReader()
    private var lastDecodeMs: Long = 0L
    @Volatile private var cameraProvider: ProcessCameraProvider? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val hasPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        setContent {
            MfcaTheme {
                var torchOn by remember { mutableStateOf(false) }
                var cameraRef by remember { mutableStateOf<Camera?>(null) }
                var errorMessage by remember { mutableStateOf<String?>(if (hasPermission) null else "未授予相机权限，无法扫描二维码") }

                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("扫描设备二维码") },
                            navigationIcon = {
                                IconButton(onClick = { finish() }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                                }
                            },
                            actions = {
                                if (cameraRef?.cameraInfo?.hasFlashUnit() == true) {
                                    TextButton(
                                        onClick = {
                                            val next = !torchOn
                                            torchOn = next
                                            cameraRef?.cameraControl?.enableTorch(next)
                                        },
                                    ) { Text(if (torchOn) "关灯" else "开灯") }
                                }
                            },
                        )
                    },
                ) { innerPadding ->
                    Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                        if (errorMessage == null) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    PreviewView(ctx).apply {
                                        scaleType = PreviewView.ScaleType.FILL_CENTER
                                        bindCamera(
                                            previewView = this,
                                            onCameraBound = { cameraRef = it },
                                            onError = { errorMessage = it },
                                        )
                                    }
                                },
                            )
                            Box(
                                modifier =
                                    Modifier.align(Alignment.Center)
                                        .size(240.dp)
                                        .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp)),
                            )
                            Surface(
                                color = Color.Black.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp),
                            ) {
                                Text(
                                    text = "请将 Syncthing 设备 ID 二维码置于框内",
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier.fillMaxSize().padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            ) {
                                Text(errorMessage.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                                Button(onClick = { finish() }) { Text("返回") }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun bindCamera(
        previewView: PreviewView,
        onCameraBound: (Camera) -> Unit,
        onError: (String) -> Unit,
    ) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener(
            {
                if (isFinishing || isDestroyed) return@addListener
                runCatching {
                    val provider = future.get()
                    cameraProvider = provider
                    val preview = Preview.Builder().build().apply { surfaceProvider = previewView.surfaceProvider }
                    val selector =
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                            )
                            .build()
                    val analysis =
                        ImageAnalysis.Builder()
                            .setResolutionSelector(selector)
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                            .apply {
                                setAnalyzer(analyzerExecutor) { image ->
                                    try {
                                        if (resultDelivered.get()) return@setAnalyzer
                                        val now = SystemClock.elapsedRealtime()
                                        if (now - lastDecodeMs < DECODE_INTERVAL_MS) return@setAnalyzer
                                        lastDecodeMs = now
                                        val plane = image.planes.firstOrNull() ?: return@setAnalyzer
                                        val buf = plane.buffer
                                        val bytes = ByteArray(buf.remaining())
                                        buf.get(bytes)
                                        val decoded =
                                            SyncthingQrHelper.decodeYPlane(bytes, image.width, image.height, plane.rowStride, qrReader)
                                        if (!decoded.isNullOrBlank()) {
                                            val normalized = SyncthingFormatHelper.normalizeDeviceId(decoded)
                                            if (resultDelivered.compareAndSet(false, true)) {
                                                runOnUiThread {
                                                    setResult(RESULT_OK, Intent().putExtra(EXTRA_SCANNED_ID, normalized))
                                                    finish()
                                                }
                                            }
                                        }
                                    } finally {
                                        image.close()
                                    }
                                }
                            }
                    provider.unbindAll()
                    val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    onCameraBound(camera)
                }.onFailure { e ->
                    onError("启动相机失败: ${e.message ?: "未知错误"}")
                }
            },
            ContextCompat.getMainExecutor(this),
        )
    }

    override fun onDestroy() {
        runCatching { cameraProvider?.unbindAll() }
        cameraProvider = null
        analyzerExecutor.shutdown()
        super.onDestroy()
    }
}

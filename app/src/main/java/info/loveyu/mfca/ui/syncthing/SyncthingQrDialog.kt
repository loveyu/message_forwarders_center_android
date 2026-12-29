package info.loveyu.mfca.ui.syncthing

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.tools.copyToolText

/** 本机 Device ID 二维码展示弹窗（始终使用白底卡片承载二维码，保证暗色主题下稳定扫码）。 */
@Composable
internal fun SyncthingDeviceQrDialog(
    deviceId: String,
    deviceName: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val bitmap = remember(deviceId) { SyncthingQrHelper.generateQrBitmap(deviceId, 560) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (deviceName.isNotBlank()) "本机二维码 · $deviceName" else "本机 Device ID 二维码") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (bitmap != null) {
                    Surface(color = Color.White, shape = MaterialTheme.shapes.medium, tonalElevation = 0.dp) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "本机 Device ID 二维码",
                            modifier = Modifier.padding(12.dp).size(220.dp),
                        )
                    }
                }
                Text(
                    text = deviceId,
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                    textAlign = TextAlign.Center,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { copyToolText(context, "Device ID", deviceId) }) { Text("复制 ID") }
                    OutlinedButton(onClick = { shareDeviceId(context, deviceId) }) { Text("分享") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

private fun shareDeviceId(context: Context, deviceId: String) {
    val intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, deviceId)
        }
    runCatching { context.startActivity(Intent.createChooser(intent, "分享 Syncthing Device ID")) }
}

package info.loveyu.mfca.ui.popup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/**
 * 通用弹窗 `card` 模式 Compose 渲染组件。
 */
@Composable
internal fun PopupCardView(
    request: PopupRequest,
    onAction: (actionId: String, inputs: Map<String, String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val inputValues =
        remember(request.requestId) {
            mutableStateMapOf<String, String>().apply {
                request.inputs.forEach { put(it.id, it.defaultValue) }
            }
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (request.message.isNotBlank()) {
            Text(
                text = request.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (request.fields.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                request.fields.forEachIndexed { idx, field ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = field.key,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = field.value,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        request.inputs.forEach { input ->
            OutlinedTextField(
                value = inputValues[input.id].orEmpty(),
                onValueChange = { inputValues[input.id] = it },
                label = { Text(input.label) },
                placeholder = if (input.placeholder.isNotBlank()) ({ Text(input.placeholder) }) else null,
                singleLine = true,
                visualTransformation =
                    if (input.password) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        val actions =
            if (request.actions.isNotEmpty()) {
                request.actions
            } else {
                listOf(PopupAction(id = "ok", label = "确定", primary = true))
            }

        if (actions.size <= 2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                actions.forEach { action ->
                    val onClick = {
                        onAction(action.id, inputValues.toMap())
                    }
                    if (action.primary) {
                        Button(
                            onClick = onClick,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(action.label)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onClick,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(action.label)
                        }
                    }
                }
            }
        } else {
            val primaryAction = actions.firstOrNull { it.primary }
            val secondaryActions = actions.filter { it !== primaryAction }
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                primaryAction?.let { action ->
                    Button(
                        onClick = { onAction(action.id, inputValues.toMap()) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(action.label)
                    }
                }
                secondaryActions.chunked(2).forEach { rowActions ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowActions.forEach { action ->
                            OutlinedButton(
                                onClick = { onAction(action.id, inputValues.toMap()) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(action.label)
                            }
                        }
                    }
                }
            }
        }
    }
}

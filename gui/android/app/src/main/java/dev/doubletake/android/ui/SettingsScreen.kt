package dev.doubletake.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.doubletake.android.model.MirrorOptions
import dev.doubletake.android.model.ResolutionPreset

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    options: MirrorOptions,
    onUpdateOptions: ((MirrorOptions) -> MirrorOptions) -> Unit,
    onResetSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var widthInput by remember(options.customWidth) { mutableStateOf(options.customWidth.toString()) }
    var heightInput by remember(options.customHeight) { mutableStateOf(options.customHeight.toString()) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("分辨率", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "选择“自动 (max)”将自适应接收端支持的最高分辨率。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ResolutionPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = options.resolutionPreset == preset,
                            onClick = { onUpdateOptions { it.copy(resolutionPreset = preset) } },
                            label = { Text(preset.displayName) },
                        )
                    }
                }

                if (options.resolutionPreset == ResolutionPreset.CUSTOM) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = widthInput,
                            onValueChange = { raw ->
                                widthInput = raw.filter { it.isDigit() }
                                widthInput.toIntOrNull()?.takeIf { it in 320..3840 }?.let { valid ->
                                    onUpdateOptions { it.copy(customWidth = valid) }
                                }
                            },
                            label = { Text("宽度 (320-3840)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        )
                        OutlinedTextField(
                            value = heightInput,
                            onValueChange = { raw ->
                                heightInput = raw.filter { it.isDigit() }
                                heightInput.toIntOrNull()?.takeIf { it in 240..2160 }?.let { valid ->
                                    onUpdateOptions { it.copy(customHeight = valid) }
                                }
                            },
                            label = { Text("高度 (240-2160)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        )
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("帧率与视频编码", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                Text(
                    text = "目标帧率",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(30, 60).forEach { targetFps ->
                        FilterChip(
                            selected = options.fps == targetFps,
                            onClick = { onUpdateOptions { it.copy(fps = targetFps) } },
                            label = { Text("$targetFps FPS") },
                        )
                    }
                }

                Text(
                    text = "视频编码器",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        "h264" to "H.264",
                        "hevc" to "HEVC (H.265)",
                        "auto" to "自动 (Auto)",
                    ).forEach { (wire, label) ->
                        FilterChip(
                            selected = options.codec.equals(wire, ignoreCase = true),
                            onClick = { onUpdateOptions { it.copy(codec = wire) } },
                            label = { Text(label) },
                        )
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("诊断与重置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Debug 详细日志", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "记录 AirPlay 握手、媒体帧及硬件编码器调试信息（下次启动会话生效）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = options.debug,
                        onCheckedChange = { enabled -> onUpdateOptions { it.copy(debug = enabled) } },
                    )
                }

                OutlinedButton(
                    onClick = onResetSettings,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("恢复默认参数设置")
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

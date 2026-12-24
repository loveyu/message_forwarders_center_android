package info.loveyu.mfca.ui.theme

import androidx.compose.ui.graphics.Color

// === 组件类型颜色 ===

// Link (蓝)
val LinkChipBgLight = Color(0xFFE3F2FD)
val LinkChipBgDark = Color(0xFF1A3A5C)
val LinkChipBorderLight = Color(0xFF1976D2)
val LinkChipBorderDark = Color(0xFF64B5F6)
val LinkChipTextLight = Color(0xFF1976D2)
val LinkChipTextDark = Color(0xFF90CAF9)

// HTTP Input (绿)
val HttpInputChipBgLight = Color(0xFFE8F5E9)
val HttpInputChipBgDark = Color(0xFF1B3A1E)
val HttpInputChipBorderLight = Color(0xFF388E3C)
val HttpInputChipBorderDark = Color(0xFF81C784)
val HttpInputChipTextLight = Color(0xFF388E3C)
val HttpInputChipTextDark = Color(0xFFA5D6A7)

// Link Input (橙)
val LinkInputChipBgLight = Color(0xFFFFF3E0)
val LinkInputChipBgDark = Color(0xFF3A2A10)
val LinkInputChipBorderLight = Color(0xFFF57C00)
val LinkInputChipBorderDark = Color(0xFFFFB74D)
val LinkInputChipTextLight = Color(0xFFF57C00)
val LinkInputChipTextDark = Color(0xFFFFCC80)

// UDP2RAW (靛蓝 Indigo)
val Udp2RawChipBgLight = Color(0xFFE8EAF6)
val Udp2RawChipBgDark = Color(0xFF1C1F3F)
val Udp2RawChipBorderLight = Color(0xFF3949AB)
val Udp2RawChipBorderDark = Color(0xFF7986CB)
val Udp2RawChipTextLight = Color(0xFF3949AB)
val Udp2RawChipTextDark = Color(0xFF9FA8DA)

// Output (青)
val OutputChipBgLight = Color(0xFFE0F2F1)
val OutputChipBgDark = Color(0xFF1A3A38)
val OutputChipBorderLight = Color(0xFF00897B)
val OutputChipBorderDark = Color(0xFF4DB6AC)
val OutputChipTextLight = Color(0xFF00897B)
val OutputChipTextDark = Color(0xFF80CBC4)

// Queue (紫)
val QueueChipBgLight = Color(0xFFF3E5F5)
val QueueChipBgDark = Color(0xFF2D1B40)
val QueueChipBorderLight = Color(0xFF7B1FA2)
val QueueChipBorderDark = Color(0xFFCE93D8)
val QueueChipTextLight = Color(0xFF7B1FA2)
val QueueChipTextDark = Color(0xFFE1BEE7)

// System Input (琥珀橘)
val SystemInputChipBgLight = Color(0xFFFFF8E1)
val SystemInputChipBgDark = Color(0xFF3A2F12)
val SystemInputChipBorderLight = Color(0xFFEF6C00)
val SystemInputChipBorderDark = Color(0xFFFFB74D)
val SystemInputChipTextLight = Color(0xFFE65100)
val SystemInputChipTextDark = Color(0xFFFFCC80)

// Rule (琥珀金)
val RuleChipBgLight = Color(0xFFFFF8E1)
val RuleChipBgDark = Color(0xFF3A3010)
val RuleChipBorderLight = Color(0xFFD97706)
val RuleChipBorderDark = Color(0xFFFBBF24)
val RuleChipTextLight = Color(0xFFB45309)
val RuleChipTextDark = Color(0xFFFCD34D)

// Plugin (洋红玫瑰)
val PluginChipBgLight = Color(0xFFFCE4EC)
val PluginChipBgDark = Color(0xFF3D1928)
val PluginChipBorderLight = Color(0xFFC2185B)
val PluginChipBorderDark = Color(0xFFF48FB1)
val PluginChipTextLight = Color(0xFFAD1457)
val PluginChipTextDark = Color(0xFFF8BBD0)

// Script (深青蓝)
val ScriptChipBgLight = Color(0xFFE0F7FA)
val ScriptChipBgDark = Color(0xFF10363D)
val ScriptChipBorderLight = Color(0xFF00838F)
val ScriptChipBorderDark = Color(0xFF4DD0E1)
val ScriptChipTextLight = Color(0xFF006064)
val ScriptChipTextDark = Color(0xFF80DEEA)

// Disabled (灰)
val DisabledChipBgLight = Color(0xFFF5F5F5)
val DisabledChipBgDark = Color(0xFF2A2A2A)
val DisabledChipBorderLight = Color(0xFFBDBDBD)
val DisabledChipBorderDark = Color(0xFF616161)
val DisabledChipTextLight = Color(0xFF757575)
val DisabledChipTextDark = Color(0xFF9E9E9E)

// === 状态指示颜色（亮色加深确保卡片/浅底胶囊文字 WCAG AA >= 4.5:1） ===

val StatusRunningLight = Color(0xFF1B5E20)
val StatusRunningDark = Color(0xFF81C784)
val StatusErrorLight = Color(0xFFB71C1C)
val StatusErrorDark = Color(0xFFEF9A9A)
val StatusWarningLight = Color(0xFF9A4D00)
val StatusWarningDark = Color(0xFFFFB74D)
val StatusDisabledLight = Color(0xFF616161)
val StatusDisabledDark = Color(0xFF9E9E9E)

// === 警告/错误卡片背景 ===

val WarningCardBgLight = Color(0xFFFFF3E0)
val WarningCardBgDark = Color(0xFF3A2A10)
val WarningCardIconLight = Color(0xFFF57C00)
val WarningCardIconDark = Color(0xFFFFB74D)

val ErrorCardBgLight = Color(0xFFFFEBEE)
val ErrorCardBgDark = Color(0xFF3A1515)
val ErrorCardIconLight = Color(0xFFF44336)
val ErrorCardIconDark = Color(0xFFEF9A9A)

// === Badge 颜色 ===

val BadgeEnabledLight = Color(0xFF4CAF50)
val BadgeEnabledDark = Color(0xFF81C784)
val BadgeDisabledLight = Color(0xFF9E9E9E)
val BadgeDisabledDark = Color(0xFF757575)

// === 日志颜色 ===

val LogErrorColor = Color(0xFFE53935)
val LogWarnColor = Color(0xFFFFA726)
val LogInfoColor = Color(0xFF43A047)
val LogDebugColor = Color(0xFF42A5F5)

// 亮/暗双主题高对比度日志色（满足卡片底面 WCAG AA >= 4.5:1）
val LogErrorColorLight = Color(0xFFB71C1C)
val LogErrorColorDark = Color(0xFFFF8A80)
val LogWarnColorLight = Color(0xFF8D4E00)
val LogWarnColorDark = Color(0xFFFFB74D)
val LogInfoColorLight = Color(0xFF1B5E20)
val LogInfoColorDark = Color(0xFF81C784)
val LogDebugColorLight = Color(0xFF0D47A1)
val LogDebugColorDark = Color(0xFF64B5F6)

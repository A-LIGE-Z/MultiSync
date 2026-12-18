package dev.multisync.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AppText(text: String, modifier: Modifier = Modifier, size: TextUnit = 14.sp,
    weight: FontWeight? = null, color: Color = Color.Unspecified, maxLines: Int = Int.MAX_VALUE) {
    Text(text, modifier = modifier, fontSize = size, lineHeight = size * 1.35f, fontWeight = weight,
        color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun SectionLabel(text: String) {
    AppText(text, Modifier.padding(start = 4.dp, top = 4.dp), size = 12.sp,
        weight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

@Composable
internal fun UiCard(modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(16.dp), content: @Composable ColumnScope.() -> Unit) {
    Card(modifier.fillMaxWidth(), cornerRadius = 18.dp, insideMargin = padding, content = content)
}

@Composable
internal fun GroupDivider() {
    Box(Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(1.dp).background(MiuixTheme.colorScheme.surfaceContainerHigh))
}

@Composable
internal fun MenuRow(title: String, summary: String = "", icon: ImageVector? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = MiuixTheme.colorScheme.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            AppText(title, weight = FontWeight.Medium)
            if (summary.isNotBlank()) AppText(summary, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
}

@Composable
internal fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit, summary: String = "", enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
        .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            AppText(title, color = if (enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onSurfaceVariantSummary)
            if (summary.isNotBlank()) AppText(summary, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 4)
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun ActionButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = true, enabled: Boolean = true, compact: Boolean = false) {
    val height = if (compact) 36.dp else 48.dp
    Button(onClick = onClick, modifier = modifier.heightIn(min = height), minHeight = height, cornerRadius = if (compact) 12.dp else 16.dp,
        enabled = enabled, insideMargin = PaddingValues(horizontal = if (compact) 10.dp else 16.dp, vertical = if (compact) 6.dp else 10.dp),
        colors = if (primary) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors()) {
        if (compact) AppText(label, weight = FontWeight.Medium, maxLines = 2, size = 12.sp)
        else AppText(label, weight = FontWeight.Medium, maxLines = 2)
    }
}

@Composable
internal fun FooterAction(label: String, onClick: () -> Unit) {
    val focus = LocalFocusManager.current
    Surface(color = MiuixTheme.colorScheme.surface) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
            ActionButton(label, { focus.clearFocus(); onClick() }, Modifier.widthIn(max = 600.dp).fillMaxWidth())
        }
    }
}

@Composable
internal fun EditField(label: String, value: String, onChange: (String) -> Unit, hint: String = "",
    keyboardType: KeyboardType = KeyboardType.Text, password: Boolean = false, multiline: Boolean = false) {
    val keyboard = LocalSoftwareKeyboardController.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AppText(label, size = 12.sp, weight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        TextField(value, onValueChange = onChange, label = "", singleLine = !multiline, maxLines = if (multiline) 3 else 1,
            insideMargin = DpSize(12.dp, 10.dp), cornerRadius = 14.dp,
            textStyle = MiuixTheme.textStyles.main.copy(fontSize = 14.sp, lineHeight = 20.sp),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = if (multiline) ImeAction.Default else ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { keyboard?.hide() }),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp))
        if (hint.isNotBlank()) AppText(hint, size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
    }
}

internal val StatusGreen = Color(0xFF16A34A)
internal val StatusAmber = Color(0xFFD97706)
internal val StatusRed = Color(0xFFDC2626)

@Composable
internal fun SegmentedControl(
    items: List<Pair<String, Int?>>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items.forEachIndexed { index, (label, count) ->
            val selected = index == selectedIndex
            val bg = if (selected) MiuixTheme.colorScheme.surface else Color.Transparent
            val textColor = if (selected) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onSurfaceVariantSummary
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(bg)
                    .then(
                        if (selected) Modifier.border(0.5.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                        else Modifier,
                    )
                    .clickable { onSelect(index) }
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppText(
                        label,
                        size = 13.sp,
                        weight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = textColor,
                        maxLines = 1,
                    )
                    if (count != null && count > 0) {
                        AppText(
                            count.toString(),
                            size = 11.sp,
                            weight = FontWeight.Medium,
                            color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.8f),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun StatusPill(text: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.13f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        AppText(text, size = 10.sp, weight = FontWeight.SemiBold, color = color, maxLines = 1)
    }
}

@Composable
internal fun FilterChipRow(
    chips: List<Triple<String, String, Int>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        chips.forEach { (key, label, count) ->
            val selected = key == selectedKey
            val bg = if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.14f) else MiuixTheme.colorScheme.surface
            val borderColor = if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.4f) else MiuixTheme.colorScheme.surfaceContainerHigh
            val textColor = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(bg)
                    .border(1.dp, borderColor, RoundedCornerShape(999.dp))
                    .clickable { onSelect(key) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AppText(label, size = 12.sp, weight = if (selected) FontWeight.SemiBold else FontWeight.Medium, color = textColor, maxLines = 1)
                AppText(count.toString(), size = 11.sp, weight = FontWeight.Medium, color = textColor.copy(alpha = 0.85f), maxLines = 1)
            }
        }
    }
}

@Composable
internal fun PillActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    tint: Color? = null,
    enabled: Boolean = true,
) {
    val bg = when {
        !enabled -> MiuixTheme.colorScheme.surfaceContainerHigh
        tint != null -> tint.copy(alpha = 0.14f)
        primary -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        !enabled -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        tint != null -> tint
        primary -> Color.White
        else -> MiuixTheme.colorScheme.onSurface
    }
    Box(
        modifier = modifier
            .heightIn(min = 34.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        AppText(label, size = 12.sp, weight = FontWeight.SemiBold, color = fg, maxLines = 1)
    }
}

@Composable
internal fun FloatingSelectionBar(
    selectedCount: Int,
    allSelected: Boolean,
    onToggleAll: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .shadow(10.dp, RoundedCornerShape(22.dp))
            .clip(RoundedCornerShape(22.dp))
            .background(MiuixTheme.colorScheme.surface)
            .border(1.dp, MiuixTheme.colorScheme.primary.copy(alpha = 0.25f), RoundedCornerShape(22.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppText("已选 $selectedCount 项", Modifier.weight(1f), size = 13.sp, weight = FontWeight.SemiBold)
            PillActionButton(if (allSelected) "取消全选" else "全选", onToggleAll, primary = false)
            PillActionButton("取消", onCancel, primary = false)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            content = actions,
        )
    }
}

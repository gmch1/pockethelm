package com.gmch.codexremote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Neutral Codex-app palette (任务 2026-11-18-codex-chat-restyle): white surfaces, near-black
 * ink, iOS-style gray for secondary text. Green stays the brand accent for interactive
 * elements outside the chat; diff colors are explicit in the badge composable.
 */
@Composable
internal fun PocketHelmTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = lightColorScheme(
        primary = Color(0xff226f50), onPrimary = Color.White,
        primaryContainer = Color(0xffdeeee3), onPrimaryContainer = Color(0xff143d2c),
        secondary = Color(0xff426451), onSecondary = Color.White,
        secondaryContainer = Color(0xffe5efe7), onSecondaryContainer = Color(0xff203c2b),
        tertiary = Color(0xff49675e), onTertiary = Color.White,
        tertiaryContainer = Color(0xffe0eee7), onTertiaryContainer = Color(0xff244037),
        background = Color.White, onBackground = Color(0xff161618),
        surface = Color.White, onSurface = Color(0xff161618),
        surfaceVariant = Color(0xfff2f2f3), onSurfaceVariant = Color(0xff8a8a8e),
        surfaceTint = Color.White, surfaceBright = Color.White, surfaceDim = Color(0xffdddddd),
        surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xfff7f7f8),
        surfaceContainer = Color(0xfff3f3f4), surfaceContainerHigh = Color(0xffededee),
        surfaceContainerHighest = Color(0xffe7e7e9),
        outline = Color(0xffc9c9cd), outlineVariant = Color(0xffe6e6e8),
        inverseSurface = Color(0xff2a2a2c), inverseOnSurface = Color(0xfff3f3f4), inversePrimary = Color(0xffa0d7b5),
        error = Color(0xffd0342c), onError = Color.White,
        errorContainer = Color(0xfffdf0ee), onErrorContainer = Color(0xff8c2721)
    ), content = content)
}

/** In-place tabs: no popup, focus request, keyboard hide/show, or TextField replacement. */
@Composable
internal fun ChoiceTabs(labels: List<String>, selected: Int, select: (Int) -> Unit,
    modifier: Modifier = Modifier, preserveEditorFocus: Boolean = false, small: Boolean = false) {
    Surface(modifier, color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp), border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.selectableGroup().padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            labels.forEachIndexed { index, label ->
                val active = index == selected
                Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                    .background(if (active) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .focusProperties { canFocus = !preserveEditorFocus }
                    .selectable(active, role = Role.Tab, onClick = { select(index) })
                    .padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                    Text(label, fontSize = if (small) 12.sp else 14.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun SelectionChip(selected: Boolean, onClick: () -> Unit, label: String, enabled: Boolean = true) {
    FilterChip(selected, onClick, enabled = enabled,
        label = { Text(label, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal) },
        leadingIcon = if (selected) ({ Icon(Icons.Outlined.Check, null, Modifier.size(16.dp)) }) else null,
        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.primary),
        border = FilterChipDefaults.filterChipBorder(enabled, selected,
            selectedBorderColor = MaterialTheme.colorScheme.primary, selectedBorderWidth = 1.dp))
}

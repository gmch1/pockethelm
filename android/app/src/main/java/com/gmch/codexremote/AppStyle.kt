package com.gmch.codexremote

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun PocketHelmTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = lightColorScheme(
        primary = Color(0xff4b66b4), onPrimary = Color.White,
        primaryContainer = Color(0xffdbe5fc), onPrimaryContainer = Color(0xff23355e),
        secondary = Color(0xff4b5e89), onSecondary = Color.White,
        secondaryContainer = Color(0xffe3eafc), onSecondaryContainer = Color(0xff26344c),
        tertiary = Color(0xff49675e), onTertiary = Color.White,
        tertiaryContainer = Color(0xffe0eee7), onTertiaryContainer = Color(0xff244037),
        background = Color.White, onBackground = Color(0xff161618),
        surface = Color.White, onSurface = Color(0xff161618),
        surfaceVariant = Color(0xfff2f2f3), onSurfaceVariant = Color(0xff60697c),
        surfaceTint = Color.White, surfaceBright = Color.White, surfaceDim = Color(0xffdddddd),
        surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xfff1f4fb),
        surfaceContainer = Color(0xfff3f3f4), surfaceContainerHigh = Color(0xffededee),
        surfaceContainerHighest = Color(0xffe7e7e9),
        outline = Color(0xffc9c9cd), outlineVariant = Color(0xffe6e6e8),
        inverseSurface = Color(0xff2a2a2c), inverseOnSurface = Color(0xfff3f3f4), inversePrimary = Color(0xffa0d7b5),
        error = Color(0xffd0342c), onError = Color.White,
        errorContainer = Color(0xfffdf0ee), onErrorContainer = Color(0xff8c2721)
    ), content = content)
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

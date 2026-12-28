package com.monroeworld.dirduo.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** DirDuo's one idea, in color: blue is where files come from, green is where they go. */
@Immutable data class DuoColors(val source: Color, val dest: Color, val folder: Color)
val LocalDuo = staticCompositionLocalOf { DuoColors(Color(0xFF3B82F6), Color(0xFF2E8B57), Color(0xFFF0A640)) }

private val dark = darkColorScheme(
    primary = Color(0xFF7DB0FF), onPrimary = Color(0xFF06224D), primaryContainer = Color(0xFF1B3A66), onPrimaryContainer = Color(0xFFD8E7FF),
    secondary = Color(0xFF74CFA0), onSecondary = Color(0xFF05301A), secondaryContainer = Color(0xFF17452D), onSecondaryContainer = Color(0xFFCFF3DE),
    background = Color(0xFF121821), onBackground = Color(0xFFE9EDF3), surface = Color(0xFF121821), onSurface = Color(0xFFE9EDF3),
    surfaceVariant = Color(0xFF1F2937), onSurfaceVariant = Color(0xFFA9B4C4),
    surfaceContainerLowest = Color(0xFF0D1219), surfaceContainerLow = Color(0xFF171F2A), surfaceContainer = Color(0xFF1A2330),
    surfaceContainerHigh = Color(0xFF212C3B), surfaceContainerHighest = Color(0xFF293647),
    outline = Color(0xFF556173), outlineVariant = Color(0xFF2B3646), error = Color(0xFFFF9A8B), onError = Color(0xFF4A0E06),
)
private val light = lightColorScheme(
    primary = Color(0xFF1F6FC6), onPrimary = Color.White, primaryContainer = Color(0xFFDCEBFD), onPrimaryContainer = Color(0xFF0B2F5B),
    secondary = Color(0xFF128A5B), onSecondary = Color.White, secondaryContainer = Color(0xFFD9F3E7), onSecondaryContainer = Color(0xFF053B25),
    background = Color(0xFFF3F5F8), onBackground = Color(0xFF1F2937), surface = Color(0xFFF3F5F8), onSurface = Color(0xFF1F2937),
    surfaceVariant = Color(0xFFE3E8EF), onSurfaceVariant = Color(0xFF556173),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFBFCFD), surfaceContainer = Color(0xFFECEFF4),
    surfaceContainerHigh = Color(0xFFE5E9F0), surfaceContainerHighest = Color(0xFFDDE3EB),
    outline = Color(0xFF8391A3), outlineVariant = Color(0xFFD5DBE4), error = Color(0xFFB3321F),
)

@Composable fun DuoTheme(content: @Composable () -> Unit) {
    val night = isSystemInDarkTheme()
    val duo = if (night) DuoColors(Color(0xFF5B9BFF), Color(0xFF4DBB83), Color(0xFFFFBB66))
    else DuoColors(Color(0xFF1F6FC6), Color(0xFF128A5B), Color(0xFFB56A00))
    CompositionLocalProvider(LocalDuo provides duo) { MaterialTheme(if (night) dark else light, content = content) }
}

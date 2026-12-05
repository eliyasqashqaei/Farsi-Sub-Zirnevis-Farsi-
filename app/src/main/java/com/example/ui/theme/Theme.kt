package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val FarsiSubColorScheme = darkColorScheme(
    primary = TealPrimary,
    onPrimary = MidnightBg,
    primaryContainer = TealContainer,
    onPrimaryContainer = TealLight,
    secondary = AmberAccent,
    onSecondary = MidnightBg,
    secondaryContainer = AmberContainer,
    onSecondaryContainer = AmberLight,
    tertiary = SkySecondary,
    onTertiary = MidnightBg,
    background = MidnightBg,
    onBackground = TextPrimary,
    surface = DeepSlateSurface,
    onSurface = TextPrimary,
    surfaceVariant = SlateCard,
    onSurfaceVariant = TextSecondary,
    surfaceContainerHigh = SlateCardElevated,
    outline = SlateBorder,
    error = RoseError,
    onError = TextPrimary,
    errorContainer = RoseContainer,
    onErrorContainer = TextPrimary
)

private val FarsiSubShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun FarsiSubTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = FarsiSubColorScheme,
        typography = FarsiSubTypography,
        shapes = FarsiSubShapes,
        content = content
    )
}

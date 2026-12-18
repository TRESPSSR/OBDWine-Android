package io.github.trespssr.vagwine.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.ColorDrawable
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

private val FallbackDarkColors = darkColorScheme(
    primary = Color(0xFFD0D5DD),
    onPrimary = Color(0xFF1B1C1E),
    primaryContainer = Color(0xFF2D3035),
    onPrimaryContainer = Color(0xFFECEEF2),
    secondary = Color(0xFFAEB5BE),
    onSecondary = Color(0xFF1F2124),
    secondaryContainer = Color(0xFF2A2C30),
    onSecondaryContainer = Color(0xFFE0E3E7),
    tertiary = Color(0xFF9EA8B3),
    onTertiary = Color(0xFF1C1E21),
    tertiaryContainer = Color(0xFF332D22),
    onTertiaryContainer = Color(0xFFF3E2C7),
    background = Color(0xFF121314),
    onBackground = Color(0xFFE5E6E8),
    surface = Color(0xFF121314),
    onSurface = Color(0xFFE5E6E8),
    surfaceVariant = Color(0xFF242629),
    onSurfaceVariant = Color(0xFFA0A4AA),
    outline = Color(0xFF474A50),
    outlineVariant = Color(0xFF2E3136),
    surfaceContainerLowest = Color(0xFF0D0E0F),
    surfaceContainerLow = Color(0xFF191A1C),
    surfaceContainer = Color(0xFF1E2022),
    surfaceContainerHigh = Color(0xFF27292C),
    surfaceContainerHighest = Color(0xFF303236),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF532320),
    onErrorContainer = Color(0xFFF9DEDC),
)

private val FallbackLightColors = lightColorScheme(
    primary = Color(0xFF2C3036),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE3E6EB),
    onPrimaryContainer = Color(0xFF16181B),
    secondary = Color(0xFF545A62),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8EAEE),
    onSecondaryContainer = Color(0xFF1D1F22),
    tertiary = Color(0xFF6A583E),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF4E4CA),
    onTertiaryContainer = Color(0xFF271D0C),
    background = Color(0xFFF8F9FA),
    onBackground = Color(0xFF1A1B1D),
    surface = Color(0xFFF8F9FA),
    onSurface = Color(0xFF1A1B1D),
    surfaceVariant = Color(0xFFE6E8EC),
    onSurfaceVariant = Color(0xFF5A5E65),
    outline = Color(0xFF9EA3AA),
    outlineVariant = Color(0xFFD5D8DD),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F3F5),
    surfaceContainer = Color(0xFFECEEF0),
    surfaceContainerHigh = Color(0xFFE4E6E9),
    surfaceContainerHighest = Color(0xFFDCDFE3),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
)

private val VagWineShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun VagWineTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> FallbackDarkColors
        else -> FallbackLightColors
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context.findActivity() ?: return@SideEffect
            activity.window.setBackgroundDrawable(ColorDrawable(colorScheme.surface.toArgb()))
            val controller = WindowCompat.getInsetsController(activity.window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = VagWineShapes,
        content = content,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

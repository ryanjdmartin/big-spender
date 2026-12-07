package com.publabs.bigspender.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.publabs.bigspender.ui.components.charts.DarkChartColors
import com.publabs.bigspender.ui.components.charts.LightChartColors
import com.publabs.bigspender.ui.components.charts.LocalChartColors

// Fallback palette for Android 10/11, which have no dynamic colour.
private val LightColors = lightColorScheme(
    primary = Color(0xFF1B6B3A),
    secondary = Color(0xFF4F6353),
    tertiary = Color(0xFF8A5100),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8BD8A0),
    secondary = Color(0xFFB6CCB8),
    tertiary = Color(0xFFFFB86B),
)

@Composable
fun BigSpenderTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }
    // Charts have their own palette (validated per mode), switched together with the theme.
    CompositionLocalProvider(LocalChartColors provides if (darkTheme) DarkChartColors else LightChartColors) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}

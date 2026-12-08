package com.icloudwar.zbridge.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val DarkColorScheme = darkColorScheme(
    primary = AmberLight,
    onPrimary = Color(0xFF352300),
    background = Ink,
    surface = Ink,
    surfaceContainerHigh = InkPanel,
    onBackground = Mist,
    onSurface = Mist,
    onSurfaceVariant = Color(0xFFB8C6C8),
    outline = Color(0xFF8A9A9D),
)

private val LightColorScheme = lightColorScheme(
    primary = AmberDark,
    onPrimary = Color.White,
    background = Mist,
    surface = Mist,
    surfaceContainerHigh = MistPanel,
    onBackground = Ink,
    onSurface = Ink,
    onSurfaceVariant = Color(0xFF425456),
    outline = Color(0xFF687A7C),
)

@Composable
fun ZBridgeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    // Dynamic color is available on Android 12+
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}

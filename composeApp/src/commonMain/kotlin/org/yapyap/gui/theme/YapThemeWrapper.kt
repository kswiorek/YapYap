package org.yapyap.gui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import org.yapyap.gui.prefs.AppearancePrefs
import org.yapyap.gui.prefs.ThemeMode

/** Composition root for YapYap theming: the palette [appearance] asks for, the system's until the preferences are read. */
@Composable
fun YapTheme(
    appearance: AppearancePrefs = AppearancePrefs(theme = ThemeMode.SYSTEM),
    content: @Composable () -> Unit,
) {
    val dark = resolveDarkTheme(appearance.theme)
    val colors = remember(appearance, dark) { paletteOf(appearance, dark) }
    CompositionLocalProvider(
        LocalYapColors provides colors,
        LocalYapType provides YapTypeScale,
    ) {
        content()
    }
}

val yapColors: YapColors
    @Composable
    @ReadOnlyComposable
    get() = LocalYapColors.current

/** Resolves the [ThemeMode] preference against the OS setting. */
@Composable
fun resolveDarkTheme(themePref: ThemeMode): Boolean = when (themePref) {
    ThemeMode.DARK -> true
    ThemeMode.LIGHT -> false
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
}

val yapType: YapType
    @Composable
    @ReadOnlyComposable
    get() = LocalYapType.current

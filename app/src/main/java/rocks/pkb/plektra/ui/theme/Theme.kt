package rocks.pkb.plektra.ui.theme

import android.app.Activity
import android.os.Build
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.SettingsImeArea
import rocks.pkb.plektra.SettingsSystemBars
import rocks.pkb.plektra.inputmethod.DeviceSpecific

internal val DarkColorScheme: ColorScheme = darkColorScheme(
    primary = Purple80,
    secondary = PurpleGrey80,
    tertiary = Pink80
)

internal val LightColorScheme: ColorScheme = lightColorScheme(
    primary = Purple40,
    secondary = PurpleGrey40,
    tertiary = Pink40
)

internal val SmokeLightColorScheme: ColorScheme = lightColorScheme(
    primary = SmokeOrange,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDCC8),
    onPrimaryContainer = Color(0xFF3A1600),
    secondary = Color(0xFF5E5A56),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE6E1DC),
    onSecondaryContainer = Color(0xFF1E1C1A),
    tertiary = Color(0xFF7A5A40),
    background = Color(0xFFFAF8F6),
    onBackground = Color(0xFF1E1C1A),
    surface = Color(0xFFFAF8F6),
    onSurface = Color(0xFF1E1C1A),
    surfaceVariant = Color(0xFFE8E4E0),
    onSurfaceVariant = Color(0xFF4A4642),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF4F1EE),
    surfaceContainer = Color(0xFFEFEBE8),
    surfaceContainerHigh = Color(0xFFE9E5E2),
    surfaceContainerHighest = Color(0xFFE3DFDC),
    surfaceTint = SmokeOrange,
    outline = Color(0xFF7B7570),
    outlineVariant = Color(0xFFCCC6C1)
)

internal val SmokeDarkColorScheme: ColorScheme = darkColorScheme(
    primary = SmokeOrange,
    onPrimary = Color(0xFF2A1000),
    primaryContainer = Color(0xFF7A3510),
    onPrimaryContainer = Color(0xFFFFDCC8),
    secondary = Color(0xFFCBC5BF),
    onSecondary = Color(0xFF33302D),
    secondaryContainer = SmokeGraphiteHigh,
    onSecondaryContainer = Color(0xFFE6E1DC),
    tertiary = Color(0xFFE2BFA0),
    background = Color(0xFF1C1B1A),
    onBackground = Color(0xFFE8E4E0),
    surface = Color(0xFF1C1B1A),
    onSurface = Color(0xFFE8E4E0),
    surfaceVariant = Color(0xFF3B3936),
    onSurfaceVariant = Color(0xFFCBC5BF),
    surfaceContainerLowest = Color(0xFF151413),
    surfaceContainerLow = Color(0xFF22211F),
    surfaceContainer = Color(0xFF272523),
    surfaceContainerHigh = Color(0xFF302E2C),
    surfaceContainerHighest = Color(0xFF3A3835),
    surfaceTint = SmokeOrange,
    outline = Color(0xFF948E88),
    outlineVariant = Color(0xFF4A4642)
)

val LocalResolvedAppTheme = staticCompositionLocalOf {
    ResolvedAppTheme(
        useDarkTheme = false,
        useOledBlack = false,
        useDynamicColor = true
    )
}

@Composable
fun rememberAppAppearancePreferences(): AppAppearancePreferences {
    if (LocalInspectionMode.current) {
        return AppAppearancePreferences()
    }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var preferences by remember(context) {
        mutableStateOf(SettingsManager.getAppAppearancePreferences(context))
    }

    DisposableEffect(context) {
        val sharedPrefs = SettingsManager.getPreferences(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (AppThemeResolver.isAppearancePreferenceKey(key)) {
                preferences = SettingsManager.getAppAppearancePreferences(context)
            }
        }
        sharedPrefs.registerOnSharedPreferenceChangeListener(listener)
        preferences = SettingsManager.getAppAppearancePreferences(context)
        onDispose {
            sharedPrefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                preferences = SettingsManager.getAppAppearancePreferences(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    return preferences
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlektraTheme(
    darkTheme: Boolean? = null,
    darkSurfaceStyle: AppDarkSurfaceStyle? = null,
    dynamicColor: Boolean? = null,
    settingsStyle: AppSettingsStyle? = null,
    applySystemBars: Boolean = true,
    statusBarOnDarkSurface: Boolean = false,
    /** A settings window: the full-screen setting hides its status bar. */
    settingsWindow: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    val systemDark = isSystemInDarkTheme()
    val storedPreferences = rememberAppAppearancePreferences()
    val effectivePreferences = AppAppearancePreferences(
        themeMode = when (darkTheme) {
            true -> AppThemeMode.DARK
            false -> AppThemeMode.LIGHT
            null -> storedPreferences.themeMode
        },
        darkSurfaceStyle = darkSurfaceStyle ?: storedPreferences.darkSurfaceStyle,
        dynamicColor = dynamicColor ?: storedPreferences.dynamicColor,
        smokePalette = storedPreferences.smokePalette,
        settingsStyle = settingsStyle ?: storedPreferences.settingsStyle,
        urbanistFont = storedPreferences.urbanistFont,
        settingsFullscreen = settingsWindow && applySystemBars && storedPreferences.settingsFullscreen,
        eInkMode = storedPreferences.eInkMode
    )
    val eInkActive = effectivePreferences.eInkMode.isActive(DeviceSpecific.isEInkDevice())
    val resolved = AppThemeResolver.resolve(
        preferences = effectivePreferences,
        systemInDarkTheme = systemDark
    )

    val baseScheme = when {
        resolved.useDynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (resolved.useDarkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        resolved.useSmokePalette -> if (resolved.useDarkTheme) SmokeDarkColorScheme else SmokeLightColorScheme
        resolved.useDarkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    val colorScheme = AppThemeResolver.applySurfaceStyle(baseScheme, resolved)

    if (applySystemBars && !view.isInEditMode) {
        // Avoid reconfiguring edge-to-edge layout on every keyboard or focus change.
        val activity = context.findActivity()
        if (activity != null) DisposableEffect(
            activity, view, statusBarOnDarkSurface, resolved.useDarkTheme, colorScheme.background
        ) {
            val window = activity.window
            // true = light system bar surface (dark icons); false = dark surface (light icons)
            val useLightStatusBar = if (statusBarOnDarkSurface) false else !resolved.useDarkTheme
            val useLightNavigationBar = !resolved.useDarkTheme

            if (activity is ComponentActivity) {
                val statusStyle = if (useLightStatusBar) {
                    SystemBarStyle.light(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    )
                } else {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                }
                val navigationStyle = if (useLightNavigationBar) {
                    SystemBarStyle.light(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    )
                } else {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                }
                activity.enableEdgeToEdge(
                    statusBarStyle = statusStyle,
                    navigationBarStyle = navigationStyle
                )
            }

            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = useLightStatusBar
                isAppearanceLightNavigationBars = useLightNavigationBar
            }
            window.setBackgroundDrawable(ColorDrawable(colorScheme.background.toArgb()))
            onDispose {}
        }
    }
    if (settingsWindow && applySystemBars && !view.isInEditMode) {
        context.findActivity()?.window?.let { window ->
            SettingsSystemBars(window, view, effectivePreferences.settingsFullscreen)
        }
    }

    CompositionLocalProvider(LocalResolvedAppTheme provides resolved) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = PlektraFonts.typography(effectivePreferences.urbanistFont)
        ) {
            if (eInkActive) {
                CompositionLocalProvider(LocalRippleConfiguration provides null) {
                    SettingsImeArea(effectivePreferences.settingsFullscreen, content)
                }
            } else {
                SettingsImeArea(effectivePreferences.settingsFullscreen, content)
            }
        }
    }
}

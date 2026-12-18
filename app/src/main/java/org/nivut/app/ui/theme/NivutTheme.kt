package org.nivut.app.ui.theme

import android.content.Context
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp

/**
 * Sistema de estilo de "מיקוד" (Mikud).
 *
 * Dos paletas, elegidas por el interruptor claro/oscuro:
 *   - OSCURO  = "Aurora Indigo"  (degradé índigo/cyan, superficies de vidrio)
 *   - CLARO   = "Moderno Sobrio" (claro, acento verde teal)
 *
 * Todas las pantallas deben leer sus colores de [LocalMikudColors] (tokens semánticos),
 * no de valores fijos, para que el interruptor funcione. Los valores salen 1:1 del
 * diseño en HTML (variables CSS por tema).
 */

/** Tokens semánticos de color de un estilo. Equivalen a las variables CSS del diseño. */
data class MikudColors(
    val isDark: Boolean,
    // Fondo y superficies
    val bg: Color,
    val backgroundBrush: Brush,
    val surface: Color,
    val surfaceSub: Color,
    val line: Color,
    val lineStrong: Color,
    // Texto
    val ink: Color,
    val muted: Color,
    // Acento
    val acc: Color,
    val accSoft: Color,
    val onAcc: Color,
    // Estado OK
    val ok: Color,
    val okSoft: Color,
    val okLine: Color,
    val okText: Color,
    // Estado advertencia
    val warn: Color,
    val warnSoft: Color,
    val warnLine: Color,
    // Estado peligro/error
    val danger: Color,
    val dangerSoft: Color,
    val dangerLine: Color,
    val dangerText: Color,
    // Botones
    val btnBrush: Brush,
    val btnFg: Color,
    val btnInkBg: Color,
    val btnInkFg: Color,
    // Barras y marco
    val barBg: Color,
    val bezel: Color,
    // Hojas (bottom sheets) y pantalla de barrera
    val sheetBg: Color,
    val sheetInk: Color,
    val gateBrush: Brush,
)

/** OSCURO — Aurora Indigo. */
val AuroraDark = MikudColors(
    isDark = true,
    bg = Color(0xFF0F172A),
    backgroundBrush = Brush.linearGradient(
        colors = listOf(Color(0xFF1E1B4B), Color(0xFF0F172A), Color(0xFF0C4A6E))
    ),
    surface = Color(0x16FFFFFF),
    surfaceSub = Color(0x8C070C18),
    line = Color(0x38A5B4FC),
    lineStrong = Color(0x7A38BDF8),
    ink = Color(0xFFF8FAFC),
    muted = Color(0xFFA5B4FC),
    acc = Color(0xFF38BDF8),
    accSoft = Color(0x2938BDF8),
    onAcc = Color(0xFF082F49),
    ok = Color(0xFF2DD4BF),
    okSoft = Color(0x292DD4BF),
    okLine = Color(0x732DD4BF),
    okText = Color(0xFFCCFBF1),
    warn = Color(0xFFFBBF24),
    warnSoft = Color(0x26FBBF24),
    warnLine = Color(0x73FBBF24),
    danger = Color(0xFFFB7185),
    dangerSoft = Color(0x29FB7185),
    dangerLine = Color(0x80FB7185),
    dangerText = Color(0xFFFFE4E6),
    btnBrush = Brush.linearGradient(colors = listOf(Color(0xFF38BDF8), Color(0xFF6366F1))),
    btnFg = Color(0xFF07111F),
    btnInkBg = Color(0xFF38BDF8),
    btnInkFg = Color(0xFF07111F),
    barBg = Color(0x850F172A),
    bezel = Color(0xFF04060B),
    sheetBg = Color(0xC70F172A),
    sheetInk = Color(0xFFF8FAFC),
    gateBrush = Brush.linearGradient(
        colors = listOf(Color(0xFF4C0519), Color(0xFF1E1B4B), Color(0xFF0F172A))
    ),
)

/** CLARO — Moderno Sobrio. */
val ModernoLight = MikudColors(
    isDark = false,
    bg = Color(0xFFF4F5F7),
    backgroundBrush = SolidColor(Color(0xFFF4F5F7)),
    surface = Color(0xFFFFFFFF),
    surfaceSub = Color(0xFFF0F2F5),
    line = Color(0xFFE3E6EB),
    lineStrong = Color(0xFFD0D5DD),
    ink = Color(0xFF101828),
    muted = Color(0xFF5C667A),
    acc = Color(0xFF0F766E),
    accSoft = Color(0xFFE6F4F2),
    onAcc = Color(0xFFFFFFFF),
    ok = Color(0xFF067647),
    okSoft = Color(0xFFECFDF3),
    okLine = Color(0xFFABEFC6),
    okText = Color(0xFF065F46),
    warn = Color(0xFFB54708),
    warnSoft = Color(0xFFFFFAEB),
    warnLine = Color(0xFFFEDF89),
    danger = Color(0xFFB42318),
    dangerSoft = Color(0xFFFEF3F2),
    dangerLine = Color(0xFFFECDCA),
    dangerText = Color(0xFF7A271A),
    btnBrush = SolidColor(Color(0xFF0F766E)),
    btnFg = Color(0xFFFFFFFF),
    btnInkBg = Color(0xFF101828),
    btnInkFg = Color(0xFFFFFFFF),
    barBg = Color(0xFFFFFFFF),
    bezel = Color(0xFF181A1F),
    sheetBg = Color(0xFFFFFFFF),
    sheetInk = Color(0xFF101828),
    gateBrush = SolidColor(Color(0xFF18181B)),
)

/** Colores del estilo activo. Las pantallas leen de acá: `LocalMikudColors.current`. */
val LocalMikudColors = staticCompositionLocalOf { AuroraDark }

/** Acceso corto a los tokens del estilo activo dentro de cualquier @Composable: `mikudColors().surface`. */
@Composable
@androidx.compose.runtime.ReadOnlyComposable
fun mikudColors(): MikudColors = LocalMikudColors.current

/**
 * Estado del interruptor claro/oscuro. Persistente en las prefs del MDM.
 * Es un estado de Compose: al cambiarlo, todas las pantallas se recomponen con el otro estilo.
 */
object MikudMode {
    private const val KEY = "mikud_dark_mode"
    var isDark by mutableStateOf(true)
        private set

    fun init(context: Context) {
        isDark = try {
            org.nivut.app.util.PrefsHelper.getMdmPrefs(context).getBoolean(KEY, true)
        } catch (_: Throwable) {
            true
        }
    }

    fun set(context: Context, dark: Boolean) {
        isDark = dark
        try {
            org.nivut.app.util.PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY, dark).apply()
        } catch (_: Throwable) { }
    }

    fun toggle(context: Context) = set(context, !isDark)
}

/** Deriva el ColorScheme de Material 3 desde los tokens, para que los componentes estándar sigan el estilo. */
private fun MikudColors.toColorScheme(): ColorScheme {
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = acc,
        onPrimary = onAcc,
        primaryContainer = accSoft,
        onPrimaryContainer = acc,
        secondary = acc,
        onSecondary = onAcc,
        secondaryContainer = accSoft,
        onSecondaryContainer = acc,
        tertiary = acc,
        background = bg,
        onBackground = ink,
        surface = surface,
        onSurface = ink,
        surfaceVariant = surfaceSub,
        onSurfaceVariant = muted,
        surfaceContainerLowest = surfaceSub,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surfaceSub,
        surfaceContainerHighest = surfaceSub,
        error = danger,
        onError = if (isDark) Color(0xFF450A0A) else Color(0xFFFFFFFF),
        errorContainer = dangerSoft,
        onErrorContainer = dangerText,
        outline = lineStrong,
        outlineVariant = line,
    )
}

private val NivutM3Shapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun isCompactScreen(): Boolean {
    val cfg = LocalConfiguration.current
    return cfg.screenWidthDp < 360 || cfg.screenHeightDp < 600
}

@Composable
fun nivutSwitchColors(): SwitchColors {
    val c = LocalMikudColors.current
    return SwitchDefaults.colors(
        checkedThumbColor = Color(0xFFFFFFFF),
        checkedTrackColor = c.acc,
        checkedBorderColor = c.acc,
        uncheckedThumbColor = c.muted,
        uncheckedTrackColor = c.surfaceSub,
        uncheckedBorderColor = c.line
    )
}

/**
 * Tema raíz de la app. Elige la paleta según [MikudMode] y la expone por [LocalMikudColors]
 * y por el ColorScheme de Material. Al togglear el modo, todo se recompone.
 */
@Composable
fun NivutM3Theme(content: @Composable () -> Unit) {
    val colors = if (MikudMode.isDark) AuroraDark else ModernoLight
    CompositionLocalProvider(LocalMikudColors provides colors) {
        MaterialTheme(
            colorScheme = colors.toColorScheme(),
            shapes = NivutM3Shapes,
            content = content
        )
    }
}

package org.nivut.app.mdm

import android.app.admin.DevicePolicyManager
import android.content.Context
import org.nivut.app.NivutApplication
import org.nivut.app.util.PrefsHelper

/**
 * Configuración de la marca de agua ("סימן מים") y sus reglas.
 *
 * Reglas del logo (definidas con el usuario):
 *  1. Solo se puede **activar** si la protección está activa ([isProtectionActive]).
 *  2. Muestra qué **perfil** está puesto ([getProfileLabel]).
 *  3. Si la protección se **apaga**, el servicio pinta un aviso en vez del sello
 *     (lo decide el servicio comparando [isEnabled] con [isProtectionActive]).
 *  4. Solo el administrador con PIN la cambia: por eso la UI vive en el panel
 *     (Dashboard), ya protegido por PIN. Esta clase solo lee/escribe las prefs MDM.
 */
object WatermarkConfig {

    const val KEY_ENABLED = "watermark_enabled"
    const val KEY_STYLE = "watermark_style"
    const val KEY_OPACITY = "watermark_opacity"   // 0..100
    const val KEY_POSITION = "watermark_position"

    const val DEFAULT_OPACITY = 70
    const val MIN_OPACITY = 15

    /** Las tres formas visuales configurables. */
    enum class Style {
        CIRCLE,  // sello circular "מוגן" (el clásico)
        LABEL,   // etiqueta de texto "מוגן · <perfil>"
        LOGO;    // insignia con el ícono de la app + "מוגן"

        companion object {
            fun from(raw: String?): Style = entries.firstOrNull { it.name == raw } ?: CIRCLE
        }
    }

    /** Las cuatro esquinas. START/END respetan RTL (START = derecha en hebreo). */
    enum class Position {
        TOP_START, TOP_END, BOTTOM_START, BOTTOM_END;

        companion object {
            fun from(raw: String?): Position = entries.firstOrNull { it.name == raw } ?: BOTTOM_END
        }
    }

    private fun prefs(context: Context) = PrefsHelper.getMdmPrefs(context)

    fun isEnabled(context: Context): Boolean = try {
        NivutApplication.isStorageUnlocked(context) && prefs(context).getBoolean(KEY_ENABLED, false)
    } catch (_: Throwable) {
        false
    }

    fun setEnabled(context: Context, value: Boolean) {
        try { prefs(context).edit().putBoolean(KEY_ENABLED, value).apply() } catch (_: Throwable) {}
    }

    fun getStyle(context: Context): Style =
        Style.from(try { prefs(context).getString(KEY_STYLE, null) } catch (_: Throwable) { null })

    fun setStyle(context: Context, style: Style) {
        try { prefs(context).edit().putString(KEY_STYLE, style.name).apply() } catch (_: Throwable) {}
    }

    fun getPosition(context: Context): Position =
        Position.from(try { prefs(context).getString(KEY_POSITION, null) } catch (_: Throwable) { null })

    fun setPosition(context: Context, position: Position) {
        try { prefs(context).edit().putString(KEY_POSITION, position.name).apply() } catch (_: Throwable) {}
    }

    fun getOpacity(context: Context): Int = try {
        prefs(context).getInt(KEY_OPACITY, DEFAULT_OPACITY).coerceIn(MIN_OPACITY, 100)
    } catch (_: Throwable) {
        DEFAULT_OPACITY
    }

    fun setOpacity(context: Context, pct: Int) {
        try { prefs(context).edit().putInt(KEY_OPACITY, pct.coerceIn(MIN_OPACITY, 100)).apply() } catch (_: Throwable) {}
    }

    /**
     * Protección activa = la app es Device Owner y no está suspendida.
     * Regla 1 (gating del interruptor) y regla 3 (aviso si se apaga).
     */
    fun isProtectionActive(context: Context): Boolean = try {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isDeviceOwnerApp(context.packageName) &&
            !prefs(context).getBoolean("nivut_suspended", false)
    } catch (_: Throwable) {
        false
    }

    /** Nombre mostrable del perfil activo (regla 2). Vacío si no se puede resolver. */
    fun getProfileLabel(context: Context): String = try {
        val id = PolicyManager(context).getAppliedMasterProfileId()
        EnrollmentProfiles.byId(id)?.label ?: ""
    } catch (_: Throwable) {
        ""
    }
}

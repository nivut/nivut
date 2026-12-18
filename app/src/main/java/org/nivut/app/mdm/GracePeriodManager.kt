package org.nivut.app.mdm

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.nivut.app.util.PrefsHelper

/**
 * GracePeriodManager — PERÍODO DE GRACIA CON CIERRE AUTOMÁTICO.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * QUÉ PIDIÓ EL DUEÑO, TEXTUAL
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * *"tiene que haber un perfil de auto personalización, donde se bloqueará todo lo no
 * kosher, y lo que no es tan claro quedará a decisión del usuario por un tiempo que yo
 * especifique, y lo mismo la tienda de apps quedará abierta, y yo pondré que por ejemplo
 * después de 2 días se cierre todo"*.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * POR QUÉ ESTO VALE MUCHO MÁS QUE UN TEMPORIZADOR
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Lo interesante no es que se cierre solo a los dos días: es **qué pasa durante esos dos
 * días**. Con el modo lista blanca en SIMULACIÓN, el equipo va anotando cada
 * dominio que quedaría afuera y lo publica al panel agregado por dominio y cantidad. O
 * sea que el período de gracia **es el mecanismo que llena el catálogo**.
 *
 * Sin esto, pasar un equipo a estricto es adivinar qué apps y qué dominios necesita esa
 * persona — y ya dejó anotado que ninguna lista escrita de antemano puede estar
 * completa (los backends cambian sin aviso y varían por país). Con esto, se le da el
 * equipo, se lo usa normal dos días, y al cerrar se cierra **con la lista de lo que esa
 * persona realmente usó**.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * LOS TRES PROBLEMAS REALES, Y CÓMO SE RESUELVE CADA UNO
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * **1. El reloj del equipo se puede atrasar, y entonces el vencimiento no llega nunca.**
 *
 * No es hipotético: este proyecto ya lo pagó dos veces. causa 3 — un equipo sin SIM
 * ni hora de red rechazaba TODOS los comandos para siempre porque el reloj estaba corrido.
 * Y — el latido no avanzaba en sueño profundo porque `Handler.postDelayed` cuenta con
 * `SystemClock.uptimeMillis`.
 *
 * Acá hay **dos relojes y se closes with el que primero venza**:
 *
 *   · **Reloj de pared** (`System.currentTimeMillis`): cuenta aunque el equipo esté
 *     apagado, que es el caso normal. Lo puede mover el usuario.
 *   · **Acumulador de tiempo real** (`SystemClock.elapsedRealtime`): avanza con el
 *     equipo encendido incluso en sueño profundo, y **no lo puede tocar nadie** — pero se
 *     reinicia en cada arranque, así que se acumula a mano en cada vuelta del Watchdog.
 *
 * Ninguno alcanza solo: el de pared se puede atrasar, y el acumulador no cuenta el tiempo
 * con el equipo apagado. Juntos, atrasar el reloj solo consigue que el cierre lo dispare
 * el otro. Y encima el perfil enciende `DISALLOW_CONFIG_DATE_TIME`, así que el usuario ni
 * siquiera puede tocar la hora — esa es la defensa de adelante; estos dos relojes son la
 * red de atrás.
 *
 * **2. Si el cierre no dispara, el equipo queda abierto para siempre.**
 *
 * Es literal el riesgo que dejó anotado para la suspensión: *"un equipo que quede
 * suspendido por olvido es un equipo sin ninguna protección — no hay expiración
 * automática"*. Acá el cierre lo fuerza el **`WatchdogWorker`**, que corre cada 15 minutos
 * y es **lo único del proyecto que sobrevive a que muera el proceso** (así lo describe el
 * mapa de archivos de la sección A). Se chequea además en el ciclo de 20 s del servicio de
 * primer plano y al arrancar el equipo, pero el Worker es el que garantiza que pase.
 *
 * **3. Al cerrar NO se pasa la lista blanca a "bloquear de verdad".**
 *
 * Sería tentador —el catálogo ya está lleno— y sería exactamente lo que pidió evitar:
 * ese paso *"va en UN equipo de prueba"*, con una persona mirando, después de revisar la
 * auditoría. El cierre aplica el perfil destino y deja la lista blanca donde estaba. Que
 * el catálogo esté completo es el REGALO del período de gracia; usarlo es una decisión.
 */
object GracePeriodManager {

    private const val TAG = "GracePeriod"

    // ─────────────────────────────────────────────────────────────────────────
    // GRACIA DE PRIMERA CONFIGURACIÓN (especificación de perfiles 1/2)
    //
    // · Dura SIEMPRE 3 días y arranca sola la primera vez (ver [ensureFirstSetupGrace]).
    // · Durante la gracia el usuario puede elegir (con PIN) qué perfil se aplica al
    //   terminar ([chooseTarget]) o terminarla ya ([PolicyManager.applyMasterProfile]
    //   con el perfil elegido, que cancela la gracia).
    // · Al vencer se aplica lo elegido; si no eligió nada, el Perfil 1 (sin internet) y
    //   se avisa con una notificación ([resolveExpiryTarget]).
    // ─────────────────────────────────────────────────────────────────────────

    /** Duración fija de la gracia: 3 días. */
    const val GRACE_DURATION_MS: Long = 3L * 24 * 60 * 60 * 1000

    /** Cuánto antes de vencer se recuerda elegir perfil. */
    const val REMIND_BEFORE_MS: Long = 24L * 60 * 60 * 1000

    /** ¿Ya se arrancó alguna vez la gracia de primera configuración? */
    private const val KEY_EVER_STARTED = "grace_ever_started"

    /** El usuario eligió (con PIN) el perfil de cierre. */
    private const val KEY_TARGET_CHOSEN = "grace_target_chosen"

    /** Ya se mandó el recordatorio de "elegí perfil" en esta gracia. */
    private const val KEY_REMINDED = "grace_choice_reminded"

    /**
     * Quedó aplicado el Perfil 1 por omisión al vencer la gracia (el usuario no eligió).
     * El panel muestra el aviso y el selector hasta que elija.
     */
    const val KEY_CHOICE_PENDING = "profile_choice_pending"

    /** Resultado de resolver el cierre: qué perfil y si fue por omisión. */
    data class ExpiryResolution(val profileId: String, val isFallback: Boolean)

    /**
     * Qué perfil aplicar al vencer. Puro: lo elegido por el usuario si es un perfil
     * elegible; cualquier otra cosa (nada, la gracia misma, un id viejo o desconocido)
     * cae al Perfil 1 y se marca como "por omisión".
     */
    fun resolveExpiryTarget(chosen: String?): ExpiryResolution {
        val canonical = EnrollmentProfiles.canonicalId(chosen)
        return if (chosen != null && canonical == chosen && EnrollmentProfiles.isSelectable(chosen)) {
            ExpiryResolution(chosen, isFallback = false)
        } else {
            ExpiryResolution(EnrollmentProfiles.PROFILE_NO_INTERNET, isFallback = true)
        }
    }

    /** ¿Toca recordar que elija perfil? Puro. */
    fun shouldRemindChoice(remainingMs: Long, chosen: Boolean, alreadyReminded: Boolean): Boolean =
        !chosen && !alreadyReminded && remainingMs in 1..REMIND_BEFORE_MS

    /**
     * ¿Hay que arrancar la gracia de primera configuración? Puro.
     *
     * Sí cuando nunca arrancó y el equipo no tiene todavía un perfil del modelo nuevo
     * (sin perfil, o con uno de los 6 niveles viejos de una versión anterior).
     */
    fun shouldStartFirstSetupGrace(everStarted: Boolean, appliedProfileId: String?, isDeviceOwner: Boolean): Boolean {
        if (everStarted || !isDeviceOwner) return false
        if (appliedProfileId.isNullOrBlank()) return true
        val canonical = EnrollmentProfiles.canonicalId(appliedProfileId)
        return canonical != appliedProfileId || EnrollmentProfiles.byId(appliedProfileId) == null
    }

    /**
     * Arranca la gracia de 3 días la primera vez. Barato cuando ya pasó (una lectura).
     * Lo llaman el Watchdog (vía [checkAndHarden]), el alta por QR y la activación.
     */
    fun ensureFirstSetupGrace(context: Context): Boolean {
        val ctx = context.applicationContext ?: context
        val p = prefs(ctx)
        if (p.getBoolean(KEY_EVER_STARTED, false)) return false
        val isOwner = try {
            val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            dpm.isDeviceOwnerApp(ctx.packageName)
        } catch (_: Exception) {
            false
        }
        val applied = p.getString("master_profile_id", "")
        if (!shouldStartFirstSetupGrace(false, applied, isOwner)) {
            if (isOwner) p.edit().putBoolean(KEY_EVER_STARTED, true).apply()
            return false
        }
        val ok = try {
            PolicyManager(ctx).applyMasterProfile(EnrollmentProfiles.PROFILE_GRACE, GRACE_DURATION_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start the first-setup grace period: ${e.message}", e)
            false
        }
        if (ok) Log.i(TAG, "First-setup grace period started (3 days).")
        return ok
    }

    /** El usuario eligió (con PIN) qué perfil se aplica al terminar la gracia. */
    fun chooseTarget(context: Context, profileId: String): Boolean {
        if (!EnrollmentProfiles.isSelectable(profileId)) return false
        prefs(context).edit()
            .putString(KEY_TARGET_PROFILE, profileId)
            .putBoolean(KEY_TARGET_CHOSEN, true)
            .apply()
        return true
    }

    fun isTargetChosen(context: Context): Boolean = prefs(context).getBoolean(KEY_TARGET_CHOSEN, false)

    fun isChoicePending(context: Context): Boolean = prefs(context).getBoolean(KEY_CHOICE_PENDING, false)

    fun clearChoicePending(context: Context) {
        prefs(context).edit().putBoolean(KEY_CHOICE_PENDING, false).apply()
    }

    /** Momento (reloj de pared) en que vence. 0 = no hay período activo. */
    private const val KEY_DEADLINE_WALL = "grace_deadline_wall"

    /** Cuánto dura en total, en ms. Se guarda para poder comparar contra el acumulador. */
    private const val KEY_DURATION_MS = "grace_duration_ms"

    /** Tiempo real acumulado con el equipo encendido, en ms. Nadie lo puede mover. */
    private const val KEY_ELAPSED_ACCUM = "grace_elapsed_accum"

    /** Valor de `elapsedRealtime` en el último chequeo, para calcular el delta. */
    private const val KEY_LAST_REALTIME = "grace_last_realtime"

    /** Qué perfil se aplica al cerrar. */
    private const val KEY_TARGET_PROFILE = "grace_target_profile"

    /** Cuándo arrancó (reloj de pared). Solo informativo, para el panel. */
    private const val KEY_STARTED_AT = "grace_started_at"

    /** Por qué se cerró la última vez. Visibilidad, igual que. */
    private const val KEY_LAST_CLOSE_REASON = "grace_last_close_reason"

    private fun prefs(context: Context) = PrefsHelper.getMdmPrefs(context)

    /** ¿Hay un período de gracia corriendo? */
    fun isActive(context: Context): Boolean =
        prefs(context).getLong(KEY_DEADLINE_WALL, 0L) > 0L

    /** Perfil que se va a aplicar al cerrar. */
    fun targetProfile(context: Context): String =
        prefs(context).getString(KEY_TARGET_PROFILE, EnrollmentProfiles.PROFILE_NO_INTERNET)
            ?: EnrollmentProfiles.PROFILE_NO_INTERNET

    fun startedAt(context: Context): Long = prefs(context).getLong(KEY_STARTED_AT, 0L)

    fun deadline(context: Context): Long = prefs(context).getLong(KEY_DEADLINE_WALL, 0L)

    fun lastCloseReason(context: Context): String =
        prefs(context).getString(KEY_LAST_CLOSE_REASON, "") ?: ""

    /**
     * Cuánto falta, en ms, según el reloj que esté MÁS ADELANTADO de los dos.
     *
     * Se devuelve el mínimo a propósito: si el usuario atrasó el reloj de pared, el que
     * manda pasa a ser el acumulador, y lo que se muestra tiene que ser el que va a
     * disparar de verdad. Mostrar el otro sería mentirle al administrador.
     */
    fun remainingMs(context: Context): Long {
        val p = prefs(context)
        val deadline = p.getLong(KEY_DEADLINE_WALL, 0L)
        if (deadline <= 0L) return 0L
        val porPared = deadline - System.currentTimeMillis()
        val duracion = p.getLong(KEY_DURATION_MS, 0L)
        val porAcumulador = duracion - p.getLong(KEY_ELAPSED_ACCUM, 0L)
        return maxOf(0L, minOf(porPared, porAcumulador))
    }

    /**
     * Arranca el período de gracia. Lo llama `PolicyManager.applyMasterProfile` cuando el
     * perfil aplicado es el de gracia.
     *
     * @param durationMs cuánto dura.
     * @param targetProfile qué perfil se aplica al cerrar (por omisión, el Perfil 1).
     */
    private const val KEY_LAST_WALL = "grace_last_wall"
    private const val KEY_LAST_BOOT_COUNT = "grace_last_boot_count"
    private const val MIN_VALID_WALL_MS = 1_700_000_000_000L
    private const val NTP_JUMP_THRESHOLD_MS = 10L * 60 * 1000L
    private val lock = Any()
    @Volatile private var lastDiskSaveRealtime = 0L

    private fun currentBootCount(context: Context): Int = try {
        android.provider.Settings.Global.getInt(
            context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            -1
        )
    } catch (_: Exception) {
        -1
    }

    /**
     * Ajusta el deadline cuando un equipo recién formateado salta desde una fecha de fábrica
     * (< nov 2023) a la hora real por NTP. Nunca extiende el deadline cuando la muestra previa
     * ya era válida ni permite superar el tiempo restante real `(durationMs - accumulatedMs)`.
     */
    internal fun adjustDeadlineForNtpJump(
        currentDeadline: Long,
        durationMs: Long,
        accumulatedMs: Long,
        wallPrevio: Long,
        wallAhora: Long,
        deltaElapsedMs: Long,
        rebootDetected: Boolean
    ): Long {
        if (rebootDetected || wallPrevio <= 0L || wallPrevio >= MIN_VALID_WALL_MS) {
            return currentDeadline
        }
        val wallDelta = wallAhora - wallPrevio
        if (wallDelta - deltaElapsedMs <= NTP_JUMP_THRESHOLD_MS) {
            return currentDeadline
        }
        val maxDeadline = wallAhora + (durationMs - accumulatedMs).coerceAtLeast(0L)
        return minOf(currentDeadline + (wallDelta - deltaElapsedMs), maxDeadline)
    }

    fun start(
        context: Context,
        durationMs: Long,
        targetProfile: String = EnrollmentProfiles.PROFILE_NO_INTERNET
    ) = synchronized(lock) {
        val ahora = System.currentTimeMillis()
        lastDiskSaveRealtime = SystemClock.elapsedRealtime()
        prefs(context).edit()
            .putLong(KEY_DEADLINE_WALL, ahora + durationMs)
            .putLong(KEY_DURATION_MS, durationMs)
            .putLong(KEY_ELAPSED_ACCUM, 0L)
            .putLong(KEY_LAST_REALTIME, lastDiskSaveRealtime)
            .putLong(KEY_LAST_WALL, ahora)
            .putInt(KEY_LAST_BOOT_COUNT, currentBootCount(context))
            .putLong(KEY_STARTED_AT, ahora)
            .putString(KEY_TARGET_PROFILE, targetProfile)
            .putBoolean(KEY_TARGET_CHOSEN, false)
            .putBoolean(KEY_REMINDED, false)
            .putBoolean(KEY_EVER_STARTED, true)
            .remove(KEY_LAST_CLOSE_REASON)
            .apply()
        Log.i(TAG, "Grace period started: ${durationMs / 60000} min, closes with '$targetProfile'.")
    }

    /** Cancela el período sin aplicar el perfil destino. Lo usa el comando del panel. */
    fun cancel(context: Context, reason: String) = synchronized(lock) {
        if (!isActive(context)) return@synchronized
        clear(context, reason)
        Log.i(TAG, "Grace period cancelled: $reason")
    }

    private fun clear(context: Context, reason: String) {
        prefs(context).edit()
            .remove(KEY_DEADLINE_WALL)
            .remove(KEY_DURATION_MS)
            .remove(KEY_ELAPSED_ACCUM)
            .remove(KEY_LAST_REALTIME)
            .remove(KEY_LAST_WALL)
            .remove(KEY_LAST_BOOT_COUNT)
            .remove(KEY_STARTED_AT)
            .putString(KEY_LAST_CLOSE_REASON, reason)
            .apply()
    }

    /**
     * El corazón: avanza el acumulador y cierra si venció.
     *
     * **Es idempotente y barato**, porque lo llaman tres ciclos distintos: el Watchdog de
     * 15 min (el que garantiza que pase), el servicio de primer plano cada 20 s (para que
     * el cierre se sienta puntual) y `BootReceiver` al arrancar. Cuando no hay período
     * activo son dos lecturas de preferencias y nada más — es la misma disciplina que
     * le impuso al ciclo de 20 s cuando se midió que gastaba 8.640 arranques de servicio
     * por día al pedo.
     *
     * @return `true` si en esta llamada se cerró el período.
     */
    fun checkAndHarden(context: Context): Boolean = synchronized(lock) {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        var deadline = p.getLong(KEY_DEADLINE_WALL, 0L)
        if (deadline <= 0L) {
            ensureFirstSetupGrace(ctx)
            return@synchronized false
        }

        val realtimeAhora = SystemClock.elapsedRealtime()
        val wallAhora = System.currentTimeMillis()
        val bootActual = currentBootCount(ctx)
        val bootPrevio = p.getInt(KEY_LAST_BOOT_COUNT, bootActual)
        val realtimePrevio = p.getLong(KEY_LAST_REALTIME, realtimeAhora)
        val wallPrevio = p.getLong(KEY_LAST_WALL, wallAhora)

        val huboReinicio = (bootActual != -1 && bootPrevio != -1 && bootActual != bootPrevio) ||
            realtimeAhora < realtimePrevio
        val delta = if (!huboReinicio) realtimeAhora - realtimePrevio else realtimeAhora
        val acumulado = p.getLong(KEY_ELAPSED_ACCUM, 0L) + maxOf(0L, delta)
        val duracion = p.getLong(KEY_DURATION_MS, 0L)

        // Si en el mismo arranque el reloj de pared dio un salto enorme hacia adelante
        // desde una fecha previa a noviembre 2023 (equipo recién formateado cuya hora salta
        // de fábrica a NTP), ajustamos el deadline acotado al remanente real.
        val newDeadline = adjustDeadlineForNtpJump(
            currentDeadline = deadline,
            durationMs = duracion,
            accumulatedMs = acumulado,
            wallPrevio = wallPrevio,
            wallAhora = wallAhora,
            deltaElapsedMs = delta,
            rebootDetected = huboReinicio
        )
        if (newDeadline != deadline) {
            val ajuste = newDeadline - deadline
            deadline = newDeadline
            p.edit()
                .putLong(KEY_DEADLINE_WALL, deadline)
                .putLong(KEY_ELAPSED_ACCUM, acumulado)
                .putLong(KEY_LAST_REALTIME, realtimeAhora)
                .putLong(KEY_LAST_WALL, wallAhora)
                .putInt(KEY_LAST_BOOT_COUNT, bootActual)
                .apply()
            lastDiskSaveRealtime = realtimeAhora
            Log.i(TAG, "NTP clock jump detected (+${ajuste / 60000} min); deadline adjusted.")
        }

        val vencioPorPared = wallAhora >= deadline
        val vencioPorAcumulador = duracion > 0L && acumulado >= duracion

        if (!vencioPorPared && !vencioPorAcumulador) {
            if (huboReinicio || realtimeAhora - lastDiskSaveRealtime >= 60_000L) {
                p.edit()
                    .putLong(KEY_ELAPSED_ACCUM, acumulado)
                    .putLong(KEY_LAST_REALTIME, realtimeAhora)
                    .putLong(KEY_LAST_WALL, wallAhora)
                    .putInt(KEY_LAST_BOOT_COUNT, bootActual)
                    .apply()
                lastDiskSaveRealtime = realtimeAhora
            }
            val restante = maxOf(0L, minOf(deadline - wallAhora, duracion - acumulado))
            if (shouldRemindChoice(restante, p.getBoolean(KEY_TARGET_CHOSEN, false), p.getBoolean(KEY_REMINDED, false))) {
                p.edit().putBoolean(KEY_REMINDED, true).apply()
                ProfileNotifier.notifyChooseBeforeGraceEnds(ctx, restante)
            }
            return@synchronized false
        }

        // El motivo se guarda y se publica al panel. No es adorno: si un equipo cierra por
        // el acumulador y no por el reloj de pared, eso significa que ALGUIEN MOVIÓ LA
        // HORA, y es un dato que el administrador quiere ver. Misma filosofía que
        // (cuando no se puede corregir, al menos que se vea) y que los contadores de
        // portal cautivo de.
        val motivo = when {
            vencioPorPared && vencioPorAcumulador -> "expired"
            vencioPorPared -> "expired (clock)"
            else -> "expired (usage time; the device clock did not reach it, it may be behind)"
        }

        val elegido = if (p.getBoolean(KEY_TARGET_CHOSEN, false)) p.getString(KEY_TARGET_PROFILE, null) else null
        val resolucion = resolveExpiryTarget(elegido)
        val destino = resolucion.profileId
        val startedAtPrev = p.getLong(KEY_STARTED_AT, 0L)
        // Se limpia ANTES de aplicar, y el orden importa: el perfil destino pasa por
        // `applyMasterProfile`, y si esa función viera el período todavía activo lo
        // volvería a arrancar. Quedaría un equipo que se "cierra" y vuelve a abrirse solo,
        // para siempre — el mismo vaivén que punto 3 costó una sesión entera.
        clear(ctx, motivo)

        val aplicado = try {
            PolicyManager(ctx).applyMasterProfile(destino)
        } catch (e: Exception) {
            Log.e(TAG, "Could not apply the closing profile '$destino': ${e.message}", e)
            false
        }
        if (!aplicado) {
            // Si falló aplicar el perfil destino, restaurar el período vencido para que el
            // próximo ciclo del Watchdog lo vuelva a intentar en vez de dejar el equipo abierto.
            p.edit()
                .putLong(KEY_DEADLINE_WALL, deadline)
                .putLong(KEY_DURATION_MS, duracion)
                .putLong(KEY_ELAPSED_ACCUM, acumulado)
                .putLong(KEY_LAST_REALTIME, realtimeAhora)
                .putLong(KEY_LAST_WALL, wallAhora)
                .putInt(KEY_LAST_BOOT_COUNT, bootActual)
                .putLong(KEY_STARTED_AT, startedAtPrev)
                .putString(KEY_TARGET_PROFILE, destino)
                .apply()
            return@synchronized false
        }
        Log.i(TAG, "Grace period closed ($motivo). Profile '$destino' applied: $aplicado")
        p.edit().putBoolean(KEY_CHOICE_PENDING, resolucion.isFallback).apply()
        ProfileNotifier.notifyGraceEnded(ctx, destino, resolucion.isFallback)

        true
    }
}

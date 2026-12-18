package org.nivut.app.security

import android.content.Context
import android.util.Base64
import org.nivut.app.util.Constants
import org.nivut.app.util.PrefsHelper
import java.security.MessageDigest
import java.security.SecureRandom

object PinManager {

    private fun generateSalt(): ByteArray {
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        return salt
    }

    private fun hashPin(pin: String, salt: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        digest.update(pin.toByteArray())
        return Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
    }

    fun saveAdminPin(context: Context, pin: String) {
        val salt = generateSalt()
        val hash = hashPin(pin, salt)
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val saltStr = Base64.encodeToString(salt, Base64.NO_WRAP)
        prefs.edit()
            .putString(Constants.KEY_PIN_HASH, hash)
            .putString(Constants.KEY_PIN_SALT, saltStr)
            .commit()
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("pin_configured_mirror", true)
            .apply()

        // Generar (si todavía no existe) el código de recuperación de emergencia por
        // dispositivo. El PIN y el código quedan SOLO en este equipo (nada se sube a ningún
        // servidor); el código se puede ver desde el panel local, detrás del PIN.
        try {
            getOrCreateRecoveryCode(context)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Pre-siembra un PIN administrativo ya hasheado (desde `/system/etc/nivut/rom_pin_seed`)
     * únicamente si todavía no existe ningún PIN guardado en `/data`. Si el administrador luego
     * cambia el PIN desde el Dashboard, ese cambio se respeta hasta un Factory Reset.
     */
    fun seedPrehashedAdminPinIfAbsent(context: Context, hashB64: String, saltB64: String): Boolean {
        if (isPinConfigured(context)) return false
        val salt = try {
            Base64.decode(saltB64, Base64.NO_WRAP)
        } catch (_: Exception) {
            return false
        }
        val hash = try {
            Base64.decode(hashB64, Base64.NO_WRAP)
        } catch (_: Exception) {
            return false
        }
        if (salt.size < 8 || hash.size != 32) return false

        val prefs = PrefsHelper.getEncryptedPrefs(context)
        prefs.edit()
            .putString(Constants.KEY_PIN_HASH, hashB64)
            .putString(Constants.KEY_PIN_SALT, saltB64)
            .commit()
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("pin_configured_mirror", true)
            .commit()

        try {
            getOrCreateRecoveryCode(context)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return true
    }

    fun isPinConfigured(context: Context): Boolean {
        val encHasPin = PrefsHelper.getEncryptedPrefs(context).contains(Constants.KEY_PIN_HASH)
        val mdmPrefs = PrefsHelper.getMdmPrefs(context)
        if (encHasPin) {
            if (!mdmPrefs.getBoolean("pin_configured_mirror", false)) {
                mdmPrefs.edit().putBoolean("pin_configured_mirror", true).commit()
            }
            return true
        }
        return mdmPrefs.getBoolean("pin_configured_mirror", false)
    }

    fun verifyPin(context: Context, inputPin: String): Boolean {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val storedHash = prefs.getString(Constants.KEY_PIN_HASH, null) ?: return false
        val saltStr = prefs.getString(Constants.KEY_PIN_SALT, null) ?: return false
        val salt = Base64.decode(saltStr, Base64.NO_WRAP)

        // Comparación en tiempo constante: evita que medir microsegundos filtre
        // información sobre en qué posición difiere el PIN (timing attack).
        return constantTimeEquals(hashPin(inputPin, salt), storedHash)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var result = 0
        for (i in a.indices) {
            result = result or (a[i].code xor b[i].code)
        }
        return result == 0
    }

    /**
     * Genera (una sola vez por dispositivo) un código de recuperación de 10
     * dígitos al azar para la purga de emergencia, lo guarda con el mismo
     * esquema hash+salt que el PIN (respaldado por EncryptedSharedPreferences
     * / Android Keystore). El texto plano queda guardado solo en este equipo
     * (preferencias cifradas) para poder mostrarlo en el panel local, detrás del
     * PIN. Nunca se envía a ningún servidor.
     */
    fun getOrCreateRecoveryCode(context: Context): String {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        prefs.getString(Constants.KEY_RECOVERY_PLAINTEXT_CACHE, null)?.let { return it }

        val rng = SecureRandom()
        val code = (1..10).map { rng.nextInt(10) }.joinToString("")
        val salt = generateSalt()
        val hash = hashPin(code, salt)
        val saltStr = Base64.encodeToString(salt, Base64.NO_WRAP)

        prefs.edit()
            .putString(Constants.KEY_RECOVERY_HASH, hash)
            .putString(Constants.KEY_RECOVERY_SALT, saltStr)
            .putString(Constants.KEY_RECOVERY_PLAINTEXT_CACHE, code)
            .commit()
        return code
    }

    /** Verifica la credencial de recuperación local (por dispositivo) para la purga de emergencia. */
    fun verifyMasterPassword(context: Context, input: String): Boolean {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val storedHash = prefs.getString(Constants.KEY_RECOVERY_HASH, null) ?: return false
        val saltStr = prefs.getString(Constants.KEY_RECOVERY_SALT, null) ?: return false
        val salt = Base64.decode(saltStr, Base64.NO_WRAP)
        return constantTimeEquals(hashPin(input, salt), storedHash)
    }

    private fun readBootCount(context: Context): Int {
        return try {
            android.provider.Settings.Global.getInt(
                context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                -1
            )
        } catch (_: Exception) {
            -1
        }
    }

    fun recordFailedAttempt(context: Context): LockoutStatus {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val count = prefs.getInt(Constants.LOCKOUT_COUNT_KEY, 0) + 1
        val editor = prefs.edit().putInt(Constants.LOCKOUT_COUNT_KEY, count)
        return if (count >= Constants.MAX_ATTEMPTS) {
            // Se guardan las DOS marcas de tiempo (reloj de pared y monotónico) más
            // el BOOT_COUNT para resistir tanto cambios de hora como reinicios.
            editor
                .putLong(Constants.LOCKOUT_TIME_KEY, System.currentTimeMillis())
                .putLong(Constants.LOCKOUT_ELAPSED_KEY, android.os.SystemClock.elapsedRealtime())
                .putInt("lockout_boot_count", readBootCount(context))
                .commit()
            LockoutStatus.LockedOut
        } else {
            editor.commit()
            LockoutStatus.Warning(Constants.MAX_ATTEMPTS - count)
        }
    }

    /**
     * El bloqueo de 5 minutos tras 5 PINs fallidos se medía solo con
     * System.currentTimeMillis, o sea con el reloj de pared del celular — y el
     * usuario puede cambiarlo a mano desde Ajustes (el proyecto no aplica
     * DISALLOW_CONFIG_DATE_TIME). Alcanzaba con adelantar la hora unos minutos para
     * que el bloqueo se diera por vencido al instante: cinco intentos, adelantar el
     * reloj, otros cinco, y así. Un PIN de 4 dígitos deja de estar protegido por
     * límite de intentos y pasa a ser cuestión de insistir.
     *
     * Ahora se exige que hayan pasado los 5 minutos según AMBOS relojes:
     *  - el de pared (que el usuario puede mover), y
     *  - SystemClock.elapsedRealtime, que cuenta desde el último arranque y que el
     *    usuario no puede adelantar desde Ajustes.
     *
     * Si el equipo se reinició (BOOT_COUNT cambió o el contador monotónico quedó por
     * debajo del valor guardado), se reanuda el bloqueo monotónico desde el arranque
     * actual si el reloj de pared parece haber sido adelantado o si sigue dentro de la
     * ventana, cerrando el bypass por reinicio + cambio de hora.
     */
    internal fun computeLockoutRemainingMs(
        wallNow: Long,
        lockWall: Long,
        monoNow: Long,
        lockMono: Long,
        sameBoot: Boolean,
        duration: Long
    ): Long {
        val monoRemaining = if (sameBoot) {
            ((lockMono + duration) - monoNow).coerceAtMost(duration)
        } else {
            duration
        }
        if (lockWall <= 0L || wallNow < lockWall) {
            return monoRemaining
        }
        val wallRemaining = ((lockWall + duration) - wallNow).coerceAtMost(duration)
        return maxOf(wallRemaining, monoRemaining)
    }

    fun getLockoutState(context: Context): LockoutState {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val count = prefs.getInt(Constants.LOCKOUT_COUNT_KEY, 0)
        if (count < Constants.MAX_ATTEMPTS) return LockoutState.Open

        val duration = Constants.LOCKOUT_DURATION_MS

        val wallNow = System.currentTimeMillis()
        val lockWall = prefs.getLong(Constants.LOCKOUT_TIME_KEY, 0L)

        val lockMono = prefs.getLong(Constants.LOCKOUT_ELAPSED_KEY, -1L)
        val lockBoot = prefs.getInt("lockout_boot_count", -1)
        val currentBoot = readBootCount(context)
        val monoNow = android.os.SystemClock.elapsedRealtime()
        val sameBoot = (lockBoot == -1 || currentBoot == -1 || lockBoot == currentBoot) &&
            lockMono >= 0L && monoNow >= lockMono

        if (!sameBoot || (lockWall > 0L && wallNow < lockWall)) {
            val edit = prefs.edit()
            if (!sameBoot) {
                edit.putLong(Constants.LOCKOUT_ELAPSED_KEY, monoNow)
                    .putInt("lockout_boot_count", currentBoot)
            }
            if (lockWall <= 0L || wallNow < lockWall) {
                val elapsedOnBoot = if (sameBoot) (monoNow - lockMono).coerceAtLeast(0L) else 0L
                edit.putLong(Constants.LOCKOUT_TIME_KEY, wallNow - elapsedOnBoot)
            }
            edit.commit()
        }

        val remaining = computeLockoutRemainingMs(
            wallNow = wallNow,
            lockWall = lockWall,
            monoNow = monoNow,
            lockMono = lockMono,
            sameBoot = sameBoot,
            duration = duration
        )
        return if (remaining > 0) {
            LockoutState.Locked(remaining)
        } else {
            resetAttempts(context)
            LockoutState.Open
        }
    }

    fun resetAttempts(context: Context) {
        PrefsHelper.getEncryptedPrefs(context).edit()
            .remove(Constants.LOCKOUT_COUNT_KEY)
            .remove(Constants.LOCKOUT_TIME_KEY)
            .remove(Constants.LOCKOUT_ELAPSED_KEY)
            .remove("lockout_boot_count")
            .commit()
    }

    /**
     * Detecta PINs triviales (todos los dígitos iguales, o secuencias
     * ascendentes/descendentes de dígitos consecutivos como "1234" o "9876").
     *
     * Antes esta función solo existía como `private fun` dentro de
     * SetupPinActivity.kt y solo se llamaba desde el botón táctil "OK" del
     * teclado en pantalla — ni el flujo de tecla física (Key.Enter) del propio
     * SetupPinActivity, ni el diálogo "Cambiar PIN de Administrador" del
     * Dashboard, la usaban. Resultado: un admin podía evitar la validación de
     * PIN débil con un teclado físico durante el setup inicial, y sobre todo
     * podía cambiar más tarde a un PIN trivial como "1234" sin ninguna
     * advertencia — debilitando en la práctica justo la protección que el
     * setup inicial intentaba exigir. Se centraliza acá para que ambos lugares
     * (y cualquier futuro) validen exactamente igual.
     */
    fun isTrivialPin(pin: String): Boolean {
        if (pin.isEmpty()) return true
        if (pin.all { it == pin[0] }) return true

        var ascending = true
        for (i in 0 until pin.length - 1) {
            if (pin[i + 1].code - pin[i].code != 1) {
                ascending = false
                break
            }
        }
        if (ascending) return true

        var descending = true
        for (i in 0 until pin.length - 1) {
            if (pin[i].code - pin[i + 1].code != 1) {
                descending = false
                break
            }
        }
        if (descending) return true

        return false
    }
}

sealed class LockoutStatus {
    object LockedOut : LockoutStatus()
    data class Warning(val remainingAttempts: Int) : LockoutStatus()
}

sealed class LockoutState {
    object Open : LockoutState()
    data class Locked(val remainingMs: Long) : LockoutState()
}

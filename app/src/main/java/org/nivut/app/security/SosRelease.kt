package org.nivut.app.security

import android.content.Context
import android.util.Base64
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.nivut.app.BuildConfig
import org.nivut.app.util.PrefsHelper
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SOS: liberación de emergencia del Device Owner por DESAFÍO-RESPUESTA FIRMADO (Ed25519),
 * 100% offline, sin panel ni servidor.
 *
 * Idea: el equipo NO guarda ningún secreto reutilizable. Guarda únicamente una clave PÚBLICA
 * Ed25519 (embebida en el APK vía BuildConfig.SOS_RELEASE_PUBKEY, inyectada desde
 * local.properties; una clave pública no es secreta). La clave PRIVADA la tiene solo el soporte
 * en su herramienta offline (support/sos-signer.html) y NUNCA está en el repo ni en el APK.
 *
 * Flujo:
 *   1. El equipo genera y muestra un DESAFÍO: nonce aleatorio + ID del dispositivo + marca de
 *      tiempo + ventana, como QR ("NSOS1C:...") y como texto dictable (Crockford base32).
 *   2. El soporte firma el desafío con la clave privada y devuelve una RESPUESTA firmada como QR
 *      ("NSOS1R:...").
 *   3. El equipo escanea la respuesta, verifica la firma con la clave pública y, si valida,
 *      ejecuta la secuencia ordenada de DeviceRelease.
 *
 * No reutilizable, por los dos lados:
 *   - UN SOLO USO en el mismo equipo: el nonce pendiente se PERSISTE en preferencias cifradas y se
 *     BORRA apenas se consume una respuesta válida (o al vencer la ventana). La misma respuesta no
 *     se acepta dos veces; anotar un código viejo no sirve porque el próximo nonce es otro.
 *   - NO usable en otro equipo: el ID del dispositivo va DENTRO de lo que se firma, así una firma
 *     para el equipo A no verifica en el B. No hay código maestro.
 *
 * El uso único (borrar el pendiente al consumir) NO depende del reloj; mover la hora no lo burla.
 * La ventana de tiempo es anti-reuso adicional, "blanda".
 */
object SosRelease {

    // --- Formato (tiene que coincidir byte a byte con support/sos-signer.html) ---
    private const val VERSION: Byte = 0x01
    private const val DOMAIN = "NIVUT-SOS-v1" // separación de dominio de la firma
    private const val CHALLENGE_PREFIX = "NSOS1C:"
    private const val RESPONSE_PREFIX = "NSOS1R:"

    private const val DID_LEN = 8
    private const val NONCE_LEN = 16
    private const val SIG_LEN = 64
    private const val PUBKEY_LEN = 32
    private const val CHALLENGE_LEN = 1 + DID_LEN + NONCE_LEN + 4 + 2 // 31
    private const val RESPONSE_LEN = 1 + SIG_LEN                      // 65 (ver + firma)

    const val TTL_MINUTES = 1440 // 24 horas (decisión del usuario)

    private const val KEY_PENDING = "sos_pending_challenge" // base64url de los 31 bytes del desafío

    private val B64 = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP

    // --------------------------------------------------------------------------------
    //  Configuración
    // --------------------------------------------------------------------------------

    /** Clave pública Ed25519 embebida (32 bytes), o null si la build no tiene SOS configurado. */
    private fun publicKey(): ByteArray? {
        val raw = BuildConfig.SOS_RELEASE_PUBKEY.trim()
        if (raw.isEmpty()) return null
        return try {
            val bytes = Base64.decode(raw, Base64.DEFAULT)
            if (bytes.size == PUBKEY_LEN) bytes else null
        } catch (_: Exception) {
            null
        }
    }

    /** true si esta build puede hacer la liberación de emergencia (tiene clave pública válida). */
    fun isConfigured(): Boolean = publicKey() != null

    // --------------------------------------------------------------------------------
    //  Device ID
    // --------------------------------------------------------------------------------

    /** Primeros 8 bytes de SHA-256(ANDROID_ID). No expone el ANDROID_ID crudo. */
    private fun deviceId(context: Context): ByteArray {
        val androidId = try {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            )
        } catch (_: Exception) {
            null
        } ?: "nivut-unknown-device"
        val digest = MessageDigest.getInstance("SHA-256").digest(androidId.toByteArray(Charsets.UTF_8))
        return digest.copyOfRange(0, DID_LEN)
    }

    // --------------------------------------------------------------------------------
    //  Desafío
    // --------------------------------------------------------------------------------

    private fun buildChallengeBytes(did: ByteArray, nonce: ByteArray, tsSeconds: Long, ttlMin: Int): ByteArray {
        val buf = ByteBuffer.allocate(CHALLENGE_LEN)
        buf.put(VERSION)
        buf.put(did)
        buf.put(nonce)
        buf.putInt(tsSeconds.toInt())     // uint32 big-endian (patrón de bits)
        buf.putShort(ttlMin.toShort())    // uint16 big-endian
        return buf.array()
    }

    private data class ParsedChallenge(
        val bytes: ByteArray,
        val did: ByteArray,
        val nonce: ByteArray,
        val tsSeconds: Long,
        val ttlMin: Int
    )

    private fun parseChallenge(bytes: ByteArray): ParsedChallenge? {
        if (bytes.size != CHALLENGE_LEN || bytes[0] != VERSION) return null
        val buf = ByteBuffer.wrap(bytes)
        buf.get() // version
        val did = ByteArray(DID_LEN); buf.get(did)
        val nonce = ByteArray(NONCE_LEN); buf.get(nonce)
        val ts = buf.int.toLong() and 0xFFFFFFFFL
        val ttl = buf.short.toInt() and 0xFFFF
        return ParsedChallenge(bytes, did, nonce, ts, ttl)
    }

    private fun isExpired(c: ParsedChallenge): Boolean {
        val nowSec = System.currentTimeMillis() / 1000L
        return nowSec > c.tsSeconds + c.ttlMin.toLong() * 60L
    }

    private fun loadPending(context: Context): ParsedChallenge? {
        val stored = PrefsHelper.getEncryptedPrefs(context).getString(KEY_PENDING, null) ?: return null
        val bytes = try {
            Base64.decode(stored, B64)
        } catch (_: Exception) {
            return null
        }
        return parseChallenge(bytes)
    }

    private fun savePending(context: Context, bytes: ByteArray) {
        PrefsHelper.getEncryptedPrefs(context).edit()
            .putString(KEY_PENDING, Base64.encodeToString(bytes, B64))
            .commit()
    }

    private fun clearPending(context: Context) {
        PrefsHelper.getEncryptedPrefs(context).edit().remove(KEY_PENDING).commit()
    }

    /**
     * Devuelve el texto del desafío ("NSOS1C:..."). Reutiliza el pendiente si sigue vigente y es
     * de ESTE equipo (así el QR no cambia en mitad del ida y vuelta con el soporte); si no, genera
     * uno nuevo y lo persiste. Un pendiente vencido se descarta y se rota.
     */
    private fun currentChallengeBytes(context: Context): ByteArray {
        val did = deviceId(context)
        val pending = loadPending(context)
        if (pending != null && !isExpired(pending) && pending.did.contentEquals(did)) {
            return pending.bytes
        }
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val tsSeconds = System.currentTimeMillis() / 1000L
        val bytes = buildChallengeBytes(did, nonce, tsSeconds, TTL_MINUTES)
        savePending(context, bytes)
        return bytes
    }

    fun challengeText(context: Context): String =
        CHALLENGE_PREFIX + Base64.encodeToString(currentChallengeBytes(context), B64)

    /** Mismo desafío en Crockford base32, en grupos de 5, para dictar por teléfono si hace falta. */
    fun challengeDictation(context: Context): String =
        crockford32(currentChallengeBytes(context)).chunked(5).joinToString("-")

    /** Fuerza un desafío nuevo (invalida el pendiente). */
    fun regenerate(context: Context) {
        clearPending(context)
        currentChallengeBytes(context)
    }

    // --------------------------------------------------------------------------------
    //  Respuesta
    // --------------------------------------------------------------------------------

    enum class FailReason { BAD_FORMAT, NO_CHALLENGE, NONCE_MISMATCH, DEVICE_MISMATCH, EXPIRED, BAD_SIGNATURE, NOT_CONFIGURED }

    sealed class Result {
        object Success : Result()
        data class Locked(val remainingMs: Long) : Result()
        data class Failed(val reason: FailReason) : Result()
    }

    /**
     * Verifica una respuesta escaneada. Aplica rate-limit (namespace SOS, misma lógica que el PIN).
     * Si valida: consume el nonce (borra el pendiente) y deja listo para ejecutar DeviceRelease.
     */
    fun verifyResponse(context: Context, scanned: String): Result {
        val pub = publicKey() ?: return Result.Failed(FailReason.NOT_CONFIGURED)

        // Rate-limit primero.
        when (val lock = PinManager.getLockoutState(context, PinManager.SOS_LOCKOUT)) {
            is LockoutState.Locked -> return Result.Locked(lock.remainingMs)
            LockoutState.Open -> {}
        }

        val text = scanned.trim()
        if (!text.startsWith(RESPONSE_PREFIX)) return Result.Failed(FailReason.BAD_FORMAT)
        val respBytes = try {
            Base64.decode(text.removePrefix(RESPONSE_PREFIX), B64)
        } catch (_: Exception) {
            return Result.Failed(FailReason.BAD_FORMAT)
        }
        if (respBytes.size != RESPONSE_LEN || respBytes[0] != VERSION) {
            return Result.Failed(FailReason.BAD_FORMAT)
        }
        val sig = respBytes.copyOfRange(1, RESPONSE_LEN)

        val pending = loadPending(context) ?: return Result.Failed(FailReason.NO_CHALLENGE)

        // A partir de acá, un fallo cuenta como intento (es una respuesta bien formada que no
        // valida): puede ser un intento de forjar. Un QR mal escaneado cae en BAD_FORMAT y NO cuenta.
        //
        // La firma se verifica SOBRE el desafío pendiente de ESTE equipo, que ya incluye el nonce +
        // el device id + la ventana de tiempo. Por eso el binding por equipo y el uso único quedan
        // atados a la propia firma, sin necesidad de reenviar el nonce en la respuesta: una firma
        // hecha para el desafío de otro equipo (otro device id) no verifica contra el nuestro.
        if (!pending.did.contentEquals(deviceId(context))) {
            // El pendiente quedó de otro equipo (p.ej. cambió el ANDROID_ID): descartarlo.
            clearPending(context)
            return fail(context, FailReason.DEVICE_MISMATCH)
        }
        if (isExpired(pending)) {
            clearPending(context) // rotar en el próximo intento
            return fail(context, FailReason.EXPIRED)
        }

        val signedMessage = DOMAIN.toByteArray(Charsets.US_ASCII) + pending.bytes
        if (!verifyEd25519(pub, signedMessage, sig)) return fail(context, FailReason.BAD_SIGNATURE)

        // Válido: consumir (un solo uso) ANTES de liberar, y limpiar el rate-limit.
        clearPending(context)
        PinManager.resetAttempts(context, PinManager.SOS_LOCKOUT)
        return Result.Success
    }

    private fun fail(context: Context, reason: FailReason): Result {
        PinManager.recordFailedAttempt(context, PinManager.SOS_LOCKOUT)
        return Result.Failed(reason)
    }

    fun lockoutState(context: Context): LockoutState =
        PinManager.getLockoutState(context, PinManager.SOS_LOCKOUT)

    // --------------------------------------------------------------------------------
    //  Cripto / utilidades
    // --------------------------------------------------------------------------------

    private fun verifyEd25519(pub: ByteArray, msg: ByteArray, sig: ByteArray): Boolean {
        if (sig.size != SIG_LEN) return false
        return try {
            val params = Ed25519PublicKeyParameters(pub, 0)
            val signer = Ed25519Signer()
            signer.init(false, params)
            signer.update(msg, 0, msg.size)
            signer.verifySignature(sig)
        } catch (_: Exception) {
            false
        }
    }

    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** Crockford base32 (sin padding). Para dictar; el canal primario es el QR. */
    private fun crockford32(data: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(CROCKFORD[(buffer ushr bits) and 0x1F])
            }
        }
        if (bits > 0) {
            sb.append(CROCKFORD[(buffer shl (5 - bits)) and 0x1F])
        }
        return sb.toString()
    }
}

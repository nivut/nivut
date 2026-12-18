package org.nivut.app

import org.nivut.app.security.PinManager
import org.nivut.app.util.ApkSignatureVerifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class Layer5HardeningTest {

    // ── PinManager backward-clock lockout freeze protection ───────────────────

    @Test
    fun computeLockoutRemainingMs_doesNotFreezeOnBackwardWallClockJump() {
        val duration = 300_000L
        val lockWall = 1_750_000_000_000L
        val lockMono = 100_000L

        // Reloj retrocedió 55 años (p. ej. 1970) cuando ya pasaron 4 minutos reales en el mismo arranque
        val remaining = PinManager.computeLockoutRemainingMs(
            wallNow = 10_000L,
            lockWall = lockWall,
            monoNow = lockMono + 240_000L,
            lockMono = lockMono,
            sameBoot = true,
            duration = duration
        )
        assertEquals(60_000L, remaining)

        // Tras los 5 minutos reales, se desbloquea aunque el reloj siga en el pasado
        val afterWindow = PinManager.computeLockoutRemainingMs(
            wallNow = 70_000L,
            lockWall = lockWall,
            monoNow = lockMono + 305_000L,
            lockMono = lockMono,
            sameBoot = true,
            duration = duration
        )
        assertTrue("Debe desbloquearse tras 5 minutos reales (obtenido=$afterWindow)", afterWindow <= 0L)
    }

    @Test
    fun computeLockoutRemainingMs_stillBlocksForwardClockJumpAndReboot() {
        val duration = 300_000L
        val lockWall = 1_750_000_000_000L
        val lockMono = 100_000L

        // Adelanto de reloj +1 hora en el mismo arranque: monoRemaining sigue mandando
        val forwardSameBoot = PinManager.computeLockoutRemainingMs(
            wallNow = lockWall + 3_600_000L,
            lockWall = lockWall,
            monoNow = lockMono + 60_000L,
            lockMono = lockMono,
            sameBoot = true,
            duration = duration
        )
        assertEquals(240_000L, forwardSameBoot)

        // Reinicio + adelanto de reloj: exige ventana completa desde el nuevo arranque
        val afterReboot = PinManager.computeLockoutRemainingMs(
            wallNow = lockWall + 3_600_000L,
            lockWall = lockWall,
            monoNow = 5_000L,
            lockMono = lockMono,
            sameBoot = false,
            duration = duration
        )
        assertEquals(duration, afterReboot)
    }

    // ── ApkSignatureVerifier multi-signer sorted digest ───────────────────────

    @Test
    fun signerSetDigest_preservesSingleSignerAndOrdersMultiSignersDeterministically() {
        val certA = byteArrayOf(1, 2, 3, 4, 5)
        val certB = byteArrayOf(9, 8, 7, 6, 5)

        val expectedSingle = MessageDigest.getInstance("SHA-256").digest(certA)
        assertArrayEquals(expectedSingle, ApkSignatureVerifier.signerSetDigest(listOf(certA)))
        assertArrayEquals(expectedSingle, ApkSignatureVerifier.signerSetDigest(listOf(certA, certA)))

        val ab = ApkSignatureVerifier.signerSetDigest(listOf(certA, certB))!!
        val ba = ApkSignatureVerifier.signerSetDigest(listOf(certB, certA))!!
        assertArrayEquals(ab, ba)
        assertNotEquals(
            ab.joinToString("") { "%02x".format(it) },
            expectedSingle.joinToString("") { "%02x".format(it) }
        )
    }
}

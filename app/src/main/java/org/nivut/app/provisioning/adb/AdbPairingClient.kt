package org.nivut.app.provisioning.adb

import android.content.Context
import org.nivut.app.R
import org.nivut.app.util.AppText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import javax.crypto.AEADBadTagException

/**
 * Wireless ADB pairing client (Android 11+, `_adb-tls-pairing._tcp`).
 *
 * Exactly compatible with `adbd` (AOSP `pairing_connection.cpp`):
 * 1. TLS 1.3 with an X.509 certificate for Nivut's persistent RSA-2048 key pair.
 * 2. Export 64 bytes of keying material (`adb-label\0`).
 * 3. SPAKE2 (Ed25519) as the client with `password = pairingCode || ekm` (`adb pair client\0`).
 * 4. `PeerInfo` exchange (8192 bytes) encrypted with AES-128-GCM (HKDF-SHA256).
 */
object AdbPairingClient {

    private val ROLE_CLIENT = "adb pair client\u0000".toByteArray(StandardCharsets.UTF_8)
    private val ROLE_SERVER = "adb pair server\u0000".toByteArray(StandardCharsets.UTF_8)

    sealed class PairingResult {
        data class Success(val pairedPublicKeyLine: String) : PairingResult()
        data class InvalidCodeOrRejected(val message: String) : PairingResult()
        data class TransportError(val message: String) : PairingResult()
    }

    suspend fun pair(
        context: Context,
        host: String,
        port: Int,
        pairingCode: String,
        connectTimeoutMs: Int = 5_000,
        ioTimeoutMs: Int = 20_000
    ): PairingResult = withContext(Dispatchers.IO) {
        val cleanCode = normalizePairingCode(pairingCode)
        if (cleanCode.isEmpty()) {
            return@withContext PairingResult.InvalidCodeOrRejected(
                AppText.get(R.string.adb_pair_empty_code)
            )
        }
        val authKey = AdbAuthKey.loadOrCreate(context)
        try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                socket.soTimeout = ioTimeoutMs

                AdbTlsChannel.handshake(
                    socket = socket,
                    authKey = authKey,
                    exportKeyingMaterialLabel = AdbTlsChannel.PAIRING_EKM_LABEL,
                    exportKeyingMaterialLength = AdbTlsChannel.PAIRING_EKM_LENGTH
                ).use { tls ->
                    val ekm = tls.exportedKeyingMaterial
                        ?: return@withContext PairingResult.TransportError("Falta keying material TLS.")
                    performPairingOverTls(
                        inputStream = tls.inputStream,
                        outputStream = tls.outputStream,
                        exportedKeyingMaterial = ekm,
                        pairingCode = cleanCode,
                        publicKeyLine = authKey.publicKeyLine()
                    )
                }
            }
        } catch (e: Exception) {
            PairingResult.TransportError("ADB pairing error ($host:$port): ${e.message}")
        }
    }

    internal fun normalizePairingCode(rawCode: String): String =
        rawCode.filter { !it.isWhitespace() }

    internal fun performPairingOverTls(
        inputStream: InputStream,
        outputStream: OutputStream,
        exportedKeyingMaterial: ByteArray,
        pairingCode: String,
        publicKeyLine: String
    ): PairingResult {
        val cleanCode = normalizePairingCode(pairingCode)
        val password = cleanCode.toByteArray(StandardCharsets.UTF_8) + exportedKeyingMaterial
        val spake2 = Spake2Context(
            role = Spake2Context.Role.ALICE,
            myName = ROLE_CLIENT,
            theirName = ROLE_SERVER
        )
        val myMsg = spake2.generateMsg(password)
        AdbPairingCodec.writePacket(
            outputStream,
            AdbPairingCodec.Packet(
                AdbPairingCodec.PROTOCOL_VERSION,
                AdbPairingCodec.PACKET_TYPE_SPAKE2_MSG,
                myMsg
            )
        )

        val serverSpake = AdbPairingCodec.readPacket(inputStream)
        if (serverSpake.version != AdbPairingCodec.PROTOCOL_VERSION ||
            serverSpake.type != AdbPairingCodec.PACKET_TYPE_SPAKE2_MSG
        ) {
            return PairingResult.TransportError(
                "Paquete SPAKE2 inesperado (v=${serverSpake.version}, tipo=${serverSpake.type})."
            )
        }

        val sharedSecret = spake2.processMsg(serverSpake.payload)
        val cipher = AdbPairingCipher(sharedSecret)

        val myPeerInfo = AdbPairingCodec.encodePeerInfo(publicKeyLine)
        val encryptedPeerInfo = cipher.encrypt(myPeerInfo)
        AdbPairingCodec.writePacket(
            outputStream,
            AdbPairingCodec.Packet(
                AdbPairingCodec.PROTOCOL_VERSION,
                AdbPairingCodec.PACKET_TYPE_PEER_INFO,
                encryptedPeerInfo
            )
        )

        val serverPeerPacket = try {
            AdbPairingCodec.readPacket(inputStream)
        } catch (_: EOFException) {
            return PairingResult.InvalidCodeOrRejected(
                AppText.get(R.string.adb_pair_wrong_code)
            )
        } catch (e: java.io.IOException) {
            // When PeerInfo validation fails because of a wrong code, adbd closes the TLS session (close_notify / RST) before replying.
            return PairingResult.InvalidCodeOrRejected(
                AppText.get(R.string.adb_pair_wrong_code_closed, e.message ?: "TLS close")
            )
        }
        if (serverPeerPacket.version != AdbPairingCodec.PROTOCOL_VERSION ||
            serverPeerPacket.type != AdbPairingCodec.PACKET_TYPE_PEER_INFO
        ) {
            return PairingResult.InvalidCodeOrRejected(
                AppText.get(R.string.adb_pair_peer_rejected)
            )
        }

        val decryptedPeer = try {
            cipher.decrypt(serverPeerPacket.payload)
        } catch (_: AEADBadTagException) {
            return PairingResult.InvalidCodeOrRejected(
                AppText.get(R.string.adb_pair_crypto_failed)
            )
        } catch (e: Exception) {
            return PairingResult.InvalidCodeOrRejected(
                AppText.get(R.string.adb_pair_bad_response, e.message ?: "")
            )
        }

        if (decryptedPeer.size != AdbPairingCodec.PEER_INFO_SIZE) {
            return PairingResult.TransportError(
                AppText.get(R.string.adb_pair_bad_size, decryptedPeer.size)
            )
        }

        return PairingResult.Success(publicKeyLine)
    }
}

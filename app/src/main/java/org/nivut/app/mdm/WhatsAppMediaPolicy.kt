package org.nivut.app.mdm

import android.content.Context
import org.nivut.app.NivutApplication
import org.nivut.app.util.PrefsHelper

/**
 * Bloqueo de **medios de WhatsApp por red (DNS)**: corta el servidor de transferencia de
 * multimedia de WhatsApp (`mmg.whatsapp.net`) para que no se puedan **descargar ni subir**
 * imágenes, videos, documentos y audios, dejando el chat de texto y las llamadas funcionando.
 *
 * Cómo funciona:
 *  - `mmg.whatsapp.net` es un subdominio de `whatsapp.net`, que normalmente está permitido
 *    (el chat lo necesita). En el trie DNS ([org.nivut.app.dns.DomainRuleTrie]) una regla
 *    `FORCE_BLOCK` más específica le gana al `ALLOW` del dominio padre, así que el chat de
 *    texto sigue abierto y solo cae el canal de medios.
 *  - [WhitelistManager.currentRules] suma estos dominios como `FORCE_BLOCK` cuando el
 *    interruptor está encendido, tanto en modo whitelist como en modo blacklist.
 *
 * Límites conocidos (bloqueo solo-DNS; validar en un teléfono real):
 *  - WhatsApp también sirve algo de multimedia por `fbcdn.net` (hosts dinámicos del tipo
 *    `media-*.cdn.fbcdn.net`), que es un CDN compartido: no se puede cortar por DNS sin
 *    riesgo de romper otras apps, así que no se incluye acá.
 *  - También caen mensajes de voz y, según la versión, miniaturas/fotos de perfil, porque
 *    comparten el mismo servidor de medios.
 *  - Un bloqueo por DNS no frena conexiones a IP literal ni DNS cifrado (DoH/DoT). La VPN de
 *    filtrado del dispositivo mitiga esto por otro lado, pero conviene verificarlo.
 */
object WhatsAppMediaPolicy {

    const val KEY_ENABLED = "whatsapp_block_media"

    /**
     * Servidor de transferencia de medios de WhatsApp. Subdominio de `whatsapp.net`
     * (permitido para el chat): se bloquea solo este, no el dominio padre.
     */
    val BLOCK_DOMAINS: List<String> = listOf(
        "mmg.whatsapp.net"
    )

    fun isEnabled(context: Context): Boolean = try {
        NivutApplication.isStorageUnlocked(context) &&
            PrefsHelper.getMdmPrefs(context).getBoolean(KEY_ENABLED, false)
    } catch (_: Throwable) {
        false
    }

    fun setEnabled(context: Context, value: Boolean) {
        try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
        } catch (_: Throwable) {}
    }
}

package org.nivut.app.mdm

import android.os.Build
import android.os.UserManager
import androidx.annotation.StringRes
import org.nivut.app.R
import org.nivut.app.util.AppText

/**
 * PolicySpec — registro DECLARATIVO de restricciones.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * DE DÓNDE SALE ESTO Y POR QUÉ VALE LA PENA
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Es el patrón `ProtectionFeature` + `FeatureRegistry` de A Bloq (SecureGuard MDM),
 * traído a Nivut. Allá cada restricción es un objeto con su id, su etiqueta, su
 * API mínima y sus métodos de aplicar/consultar, y **la interfaz entera se genera
 * desde una sola lista**.
 *
 * En Nivut, hasta ahora, agregar una restricción significaba tocar CINCO lugares a
 * mano y que no se olvidara ninguno:
 *
 *   1. `PolicyManager`  — el setter y el getter
 *   2. `PolicyManager.reapplyAllRestrictions` — para que sobreviva a un reinicio
 *   3-5. (en la versión con servidor) el receptor de comandos remotos, la lista de
 *        comandos permitidos del backend y el interruptor del panel web — ya no existen
 *
 * (más el perfil exportable, que son dos lugares más). La sesión del 2/9 midió que los
 * cinco estaban alineados —106 comandos permitidos, 105 manejados, y la única
 * diferencia es `VERIFY_PIN`, que es correcta— pero es una alineación sostenida a mano:
 * se rompe sola en cuanto alguien agregue una política y se saltee un archivo, y el
 * síntoma sería una restricción que el panel ofrece y el equipo ignora en silencio.
 *
 * Con este registro, para las restricciones que viven acá **solo se toca esta lista**.
 * El servicio de FCM, la reaplicación al arrancar, el reporte al panel y el perfil
 * exportable la recorren. En el panel siguen haciendo falta el HTML y el `ALLOWED_COMMANDS`
 * de la Cloud Function (son otro lenguaje y otro despliegue), pero se generan desde acá:
 * ver `tools/generar_policies.md`.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * POR QUÉ NO SE MIGRÓ TODO `PolicyManager` A ESTE PATRÓN
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Porque `PolicyManager.kt` son 91 KB con lógica que NO es "una restricción del DPM":
 * suspensión de Nivut, arranque protegido, presets HMAC, bloqueo de internet por
 * proxy, Knox, FRP. Reescribir eso entero sin poder compilar sería temerario. Este
 * registro cubre las restricciones que son **exactamente** "una constante `DISALLOW_*`
 * puesta o sacada", que son las que se agregan seguido y donde el error de omisión es
 * caro. Las que ya existían se dejaron donde estaban a propósito: moverlas no arregla
 * nada y sí puede romper algo.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * SOBRE `minSdk`
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Las constantes son `String` compiladas en línea, así que nombrarlas nunca falla en
 * tiempo de ejecución aunque el equipo sea viejo. Lo que sí pasa es que Android
 * **ignora en silencio** una restricción que su versión no conoce: se guarda y no hace
 * nada. Por eso cada entrada declara su API mínima y se reporta al panel qué equipos la
 * soportan de verdad — el mismo problema que ya se documentó para las reglas DNS por app
 * (`perAppDnsRulesSupported`), donde el panel mostraba el interruptor activado en
 * equipos donde la regla no regía.
 */
data class ExtraRestriction(
    /** Clave corta y estable. Se usa en el perfil exportable y para armar el campo del panel. */
    val id: String,
    /** La constante real de `UserManager` que se le pasa a `addUserRestriction`. */
    val restriction: String,
    /** Localized label string resource. */
    @StringRes val labelRes: Int,
    /** One line explaining what it closes. Used as the switch description. */
    @StringRes val descriptionRes: Int,
    /** API mínima en que Android entiende esta restricción. */
    val minSdk: Int,
    /** Comando FCM que la activa. */
    val blockCommand: String,
    /** Nombre del comando que la desactiva (identificador interno, sin uso remoto). */
    val unblockCommand: String,
    /** Nombre del campo de estado (identificador interno, sin uso remoto). */
    val reportField: String
) {
    val label: String get() = AppText.get(labelRes)
    val description: String get() = AppText.get(descriptionRes)

    /** Can this device really apply it? */
    val supportedHere: Boolean
        get() = Build.VERSION.SDK_INT >= minSdk
}

object PolicySpec {

    /**
     * Restricciones que A Bloq maneja y Nivut no tenía. A Bloq cubre 39 constantes
     * `DISALLOW_*`; Nivut cubría 20. Estas son las 20 que faltaban y que tienen
     * sentido en un equipo kosher.
     *
     * **La más importante de toda la lista es `no_config_private_dns`** — ver el
     * comentario de `WatchdogForegroundService` sobre por qué reemplaza a reimponer
     * "DNS privado apagado" cada 60 segundos.
     */
    val EXTRA_RESTRICTIONS: List<ExtraRestriction> = listOf(
        ExtraRestriction(
            id = "privateDns",
            restriction = UserManager.DISALLOW_CONFIG_PRIVATE_DNS,
            labelRes = R.string.restr_privateDns_label,
            descriptionRes = R.string.restr_privateDns_desc,
            minSdk = Build.VERSION_CODES.Q,
            blockCommand = "BLOCK_PRIVATE_DNS",
            unblockCommand = "UNBLOCK_PRIVATE_DNS",
            reportField = "privateDnsBlocked"
        ),
        ExtraRestriction(
            id = "sms",
            restriction = UserManager.DISALLOW_SMS,
            labelRes = R.string.restr_sms_label,
            descriptionRes = R.string.restr_sms_desc,
            minSdk = Build.VERSION_CODES.M,
            blockCommand = "BLOCK_SMS",
            unblockCommand = "UNBLOCK_SMS",
            reportField = "smsBlocked"
        ),
        ExtraRestriction(
            id = "outgoingCalls",
            restriction = UserManager.DISALLOW_OUTGOING_CALLS,
            labelRes = R.string.restr_outgoingCalls_label,
            descriptionRes = R.string.restr_outgoingCalls_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_OUTGOING_CALLS",
            unblockCommand = "UNBLOCK_OUTGOING_CALLS",
            reportField = "outgoingCallsBlocked"
        ),
        ExtraRestriction(
            id = "configLocation",
            restriction = UserManager.DISALLOW_CONFIG_LOCATION,
            labelRes = R.string.restr_configLocation_label,
            descriptionRes = R.string.restr_configLocation_desc,
            minSdk = Build.VERSION_CODES.P,
            blockCommand = "BLOCK_CONFIG_LOCATION",
            unblockCommand = "UNBLOCK_CONFIG_LOCATION",
            reportField = "configLocationBlocked"
        ),
        ExtraRestriction(
            id = "shareLocation",
            restriction = UserManager.DISALLOW_SHARE_LOCATION,
            labelRes = R.string.restr_shareLocation_label,
            descriptionRes = R.string.restr_shareLocation_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_SHARE_LOCATION",
            unblockCommand = "UNBLOCK_SHARE_LOCATION",
            reportField = "shareLocationBlocked"
        ),
        ExtraRestriction(
            id = "autofill",
            restriction = UserManager.DISALLOW_AUTOFILL,
            labelRes = R.string.restr_autofill_label,
            descriptionRes = R.string.restr_autofill_desc,
            minSdk = Build.VERSION_CODES.O,
            blockCommand = "BLOCK_AUTOFILL",
            unblockCommand = "UNBLOCK_AUTOFILL",
            reportField = "autofillBlocked"
        ),
        ExtraRestriction(
            id = "contentCapture",
            restriction = UserManager.DISALLOW_CONTENT_CAPTURE,
            labelRes = R.string.restr_contentCapture_label,
            descriptionRes = R.string.restr_contentCapture_desc,
            minSdk = Build.VERSION_CODES.Q,
            blockCommand = "BLOCK_CONTENT_CAPTURE",
            unblockCommand = "UNBLOCK_CONTENT_CAPTURE",
            reportField = "contentCaptureBlocked"
        ),
        ExtraRestriction(
            id = "printing",
            restriction = UserManager.DISALLOW_PRINTING,
            labelRes = R.string.restr_printing_label,
            descriptionRes = R.string.restr_printing_desc,
            minSdk = Build.VERSION_CODES.P,
            blockCommand = "BLOCK_PRINTING",
            unblockCommand = "UNBLOCK_PRINTING",
            reportField = "printingBlocked"
        ),
        ExtraRestriction(
            id = "usbFileTransfer",
            restriction = UserManager.DISALLOW_USB_FILE_TRANSFER,
            labelRes = R.string.restr_usbFileTransfer_label,
            descriptionRes = R.string.restr_usbFileTransfer_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_USB_FILE_TRANSFER",
            unblockCommand = "UNBLOCK_USB_FILE_TRANSFER",
            reportField = "usbFileTransferBlocked"
        ),
        ExtraRestriction(
            id = "dataRoaming",
            restriction = UserManager.DISALLOW_DATA_ROAMING,
            labelRes = R.string.restr_dataRoaming_label,
            descriptionRes = R.string.restr_dataRoaming_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_DATA_ROAMING",
            unblockCommand = "UNBLOCK_DATA_ROAMING",
            reportField = "dataRoamingBlocked"
        ),
        ExtraRestriction(
            id = "airplaneMode",
            restriction = UserManager.DISALLOW_AIRPLANE_MODE,
            labelRes = R.string.restr_airplaneMode_label,
            descriptionRes = R.string.restr_airplaneMode_desc,
            minSdk = Build.VERSION_CODES.P,
            blockCommand = "BLOCK_AIRPLANE_MODE",
            unblockCommand = "UNBLOCK_AIRPLANE_MODE",
            reportField = "airplaneModeBlocked"
        ),
        ExtraRestriction(
            id = "ambientDisplay",
            restriction = UserManager.DISALLOW_AMBIENT_DISPLAY,
            labelRes = R.string.restr_ambientDisplay_label,
            descriptionRes = R.string.restr_ambientDisplay_desc,
            minSdk = Build.VERSION_CODES.P,
            blockCommand = "BLOCK_AMBIENT_DISPLAY",
            unblockCommand = "UNBLOCK_AMBIENT_DISPLAY",
            reportField = "ambientDisplayBlocked"
        ),
        ExtraRestriction(
            id = "systemErrorDialogs",
            restriction = UserManager.DISALLOW_SYSTEM_ERROR_DIALOGS,
            labelRes = R.string.restr_systemErrorDialogs_label,
            descriptionRes = R.string.restr_systemErrorDialogs_desc,
            minSdk = Build.VERSION_CODES.P,
            blockCommand = "BLOCK_SYSTEM_ERROR_DIALOGS",
            unblockCommand = "UNBLOCK_SYSTEM_ERROR_DIALOGS",
            reportField = "systemErrorDialogsBlocked"
        ),
        ExtraRestriction(
            id = "setWallpaper",
            restriction = UserManager.DISALLOW_SET_WALLPAPER,
            labelRes = R.string.restr_setWallpaper_label,
            descriptionRes = R.string.restr_setWallpaper_desc,
            minSdk = Build.VERSION_CODES.N,
            blockCommand = "BLOCK_SET_WALLPAPER",
            unblockCommand = "UNBLOCK_SET_WALLPAPER",
            reportField = "setWallpaperBlocked"
        ),
        ExtraRestriction(
            id = "setUserIcon",
            restriction = UserManager.DISALLOW_SET_USER_ICON,
            labelRes = R.string.restr_setUserIcon_label,
            descriptionRes = R.string.restr_setUserIcon_desc,
            minSdk = Build.VERSION_CODES.M,
            blockCommand = "BLOCK_SET_USER_ICON",
            unblockCommand = "UNBLOCK_SET_USER_ICON",
            reportField = "setUserIconBlocked"
        ),
        ExtraRestriction(
            id = "configCredentials",
            restriction = UserManager.DISALLOW_CONFIG_CREDENTIALS,
            labelRes = R.string.restr_configCredentials_label,
            descriptionRes = R.string.restr_configCredentials_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_CONFIG_CREDENTIALS",
            unblockCommand = "UNBLOCK_CONFIG_CREDENTIALS",
            reportField = "configCredentialsBlocked"
        ),
        ExtraRestriction(
            id = "configCellBroadcasts",
            restriction = UserManager.DISALLOW_CONFIG_CELL_BROADCASTS,
            labelRes = R.string.restr_configCellBroadcasts_label,
            descriptionRes = R.string.restr_configCellBroadcasts_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_CONFIG_CELL_BROADCASTS",
            unblockCommand = "UNBLOCK_CONFIG_CELL_BROADCASTS",
            reportField = "configCellBroadcastsBlocked"
        ),
        ExtraRestriction(
            id = "outgoingBeam",
            restriction = UserManager.DISALLOW_OUTGOING_BEAM,
            labelRes = R.string.restr_outgoingBeam_label,
            descriptionRes = R.string.restr_outgoingBeam_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_OUTGOING_BEAM",
            unblockCommand = "UNBLOCK_OUTGOING_BEAM",
            reportField = "outgoingBeamBlocked"
        ),
        ExtraRestriction(
            id = "unmuteMicrophone",
            restriction = UserManager.DISALLOW_UNMUTE_MICROPHONE,
            labelRes = R.string.restr_unmuteMicrophone_label,
            descriptionRes = R.string.restr_unmuteMicrophone_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_UNMUTE_MICROPHONE",
            unblockCommand = "UNBLOCK_UNMUTE_MICROPHONE",
            reportField = "unmuteMicrophoneBlocked"
        ),
        ExtraRestriction(
            id = "removeManagedProfile",
            restriction = UserManager.DISALLOW_REMOVE_MANAGED_PROFILE,
            labelRes = R.string.restr_removeManagedProfile_label,
            descriptionRes = R.string.restr_removeManagedProfile_desc,
            minSdk = Build.VERSION_CODES.LOLLIPOP,
            blockCommand = "BLOCK_REMOVE_MANAGED_PROFILE",
            unblockCommand = "UNBLOCK_REMOVE_MANAGED_PROFILE",
            reportField = "removeManagedProfileBlocked"
        )
    )

    /** Devuelve la entrada cuyo comando de activar coincide, o `null`. */
    fun byBlockCommand(command: String): ExtraRestriction? =
        EXTRA_RESTRICTIONS.firstOrNull { it.blockCommand == command }

    /** Devuelve la entrada cuyo comando de desactivar coincide, o `null`. */
    fun byUnblockCommand(command: String): ExtraRestriction? =
        EXTRA_RESTRICTIONS.firstOrNull { it.unblockCommand == command }

    /** Devuelve la entrada por su id de perfil, o `null`. */
    fun byId(id: String): ExtraRestriction? =
        EXTRA_RESTRICTIONS.firstOrNull { it.id == id }
}

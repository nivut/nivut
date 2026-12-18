package org.nivut.app.mdm

import android.os.UserManager
import androidx.annotation.StringRes
import org.json.JSONObject
import org.nivut.app.R
import org.nivut.app.util.AppText

/**
 * EnrollmentProfiles — PERFILES DE USO DE NIVUT.
 *
 * Dos perfiles elegibles por el usuario (con PIN) y un perfil interno de gracia:
 *
 *  · **Perfil 1 — "Sin internet"** ([PROFILE_NO_INTERNET]): ninguna app tiene internet
 *    (ni Wi-Fi ni datos). Llamadas y SMS funcionan. Se pueden instalar APK sin conexión.
 *  · **Perfil 2 — "Apps seleccionadas con internet"** ([PROFILE_SELECTED_APPS]): igual
 *    que el 1, pero Gmail, Waze y las apps que el usuario agregue (con PIN) tienen
 *    internet. Además se permite agregar una cuenta de Google y sincronizarla.
 *  · **Gracia** ([PROFILE_GRACE], no elegible): los primeros 3 días desde la primera
 *    configuración. Internet abierto (con el filtro DNS) para instalar y configurar apps.
 *    Al vencer, se aplica el perfil elegido; si no se eligió, el Perfil 1.
 *
 * **Regla fija en todos los perfiles y en la gracia:** los navegadores web quedan
 * siempre bloqueados, incluidos los escondidos dentro de apps (Custom Tabs, enlaces
 * abiertos en WebView, anuncios). Se bloquea la NAVEGACIÓN, no el renderizado: el
 * cuerpo de un mail en Gmail o el mapa de Waze siguen funcionando.
 *
 * Para agregar un perfil: sumar un [MasterProfile] a [ALL] (marcado `selectable` si el
 * usuario lo puede elegir) con su [NetworkMode]. Nada más depende de cuántos haya.
 *
 * Este archivo es puro (sin `Context`): quien aplica es
 * `PolicyManager.applyMasterProfile`, que firma el objeto y lo pasa a
 * `importPolicyPresetJson` — un solo camino de aplicación, probado en la JVM.
 * ⚠️ Las claves de abajo tienen que existir en `importPolicyPresetJson`.
 */
object EnrollmentProfiles {

    /** Perfil 1: ninguna app con internet. */
    const val PROFILE_NO_INTERNET = "sin_internet"

    /** Perfil 2: solo las apps de la lista (Gmail, Waze y las que agregue el usuario). */
    const val PROFILE_SELECTED_APPS = "apps_con_internet"

    /** Período de gracia de la primera configuración. No es elegible por el usuario. */
    const val PROFILE_GRACE = "gracia"

    const val PKG_GMAIL = "com.google.android.gm"
    const val PKG_WAZE = "com.waze"

    /** Lista de internet por omisión del Perfil 2: solo Gmail y Waze. */
    val DEFAULT_INTERNET_APPS: Set<String> = linkedSetOf(PKG_GMAIL, PKG_WAZE)

    /**
     * Ids de versiones anteriores (los 6 niveles viejos). Un equipo que tenga guardado
     * uno de estos se trata como el perfil nuevo más seguro: el Perfil 1. Solo migración.
     */
    private val LEGACY_IDS: Map<String, String> = mapOf(
        "solo_llamadas" to PROFILE_NO_INTERNET,
        "kosher_estricto" to PROFILE_NO_INTERNET,
        "trabajo" to PROFILE_NO_INTERNET,
        "lite" to PROFILE_NO_INTERNET,
        "base_minima" to PROFILE_NO_INTERNET
    )

    /** Cómo se reparte internet entre las apps. Ver `InternetAccessPolicy`. */
    enum class NetworkMode(val key: String) {
        /** Todas las apps con internet, pasando por el filtro DNS (gracia). */
        OPEN("abierto"),
        /** Ninguna app con internet. */
        NONE("ninguna"),
        /** Solo las apps de la lista del usuario (más lo técnico que necesiten). */
        ALLOWLIST("lista");

        companion object {
            /** Valor desconocido o ausente = `null`. */
            fun fromKey(raw: String?): NetworkMode? = entries.firstOrNull { it.key == raw }
        }
    }

    /**
     * @param restrictions  Restricciones `DISALLOW_*` fijas (las de instalación se agregan
     *                      en [buildData] según el interruptor de PIN para APK).
     * @param switches      Interruptores con las claves EXACTAS de `importPolicyPresetJson`.
     * @param network       Reparto de internet.
     * @param allowGoogleAccount Deja internet a Play services (gms/gsf) para agregar una
     *                      cuenta de Google y sincronizar.
     * @param selectable    Si el usuario lo puede elegir en el selector.
     */
    data class MasterProfile(
        val id: String,
        @StringRes val labelRes: Int,
        @StringRes val summaryRes: Int,
        @StringRes val warningRes: Int?,
        val restrictions: Map<String, Boolean>,
        val switches: Map<String, Boolean>,
        val storeMode: String? = null,
        val iabMode: String? = null,
        val network: NetworkMode,
        val allowGoogleAccount: Boolean,
        val selectable: Boolean
    ) {
        /** Localized texts, resolved against the current system language. */
        val label: String get() = AppText.get(labelRes)
        val summary: String get() = AppText.get(summaryRes)
        val warning: String? get() = warningRes?.let { AppText.get(it) }

        /** Restricciones en `true` que no se pueden aplicar durante el alta por QR. */
        val postAlta: Set<String> get() = restrictions.filterValues { it }.keys.intersect(POST_ALTA)

        /** ¿Este perfil corta internet a las apps que no están en la lista? */
        val blocksInternet: Boolean get() = network != NetworkMode.OPEN
    }

    /**
     * Restricciones que impedirían terminar el alta por QR (agregar la cuenta de Google,
     * fijar el idioma). Ningún perfil actual las pone en `true`.
     */
    val POST_ALTA: Set<String> = setOf(
        UserManager.DISALLOW_MODIFY_ACCOUNTS,
        UserManager.DISALLOW_CONFIG_LOCALE
    )

    /** Piso anti-manipulación de todos los perfiles. */
    private val ANTI_TAMPER: Map<String, Boolean> = mapOf(
        UserManager.DISALLOW_FACTORY_RESET to true,
        UserManager.DISALLOW_SAFE_BOOT to true,
        UserManager.DISALLOW_DEBUGGING_FEATURES to true,
        // Nivut está protegido como Device Owner; el usuario puede desinstalar apps normales.
        UserManager.DISALLOW_UNINSTALL_APPS to false,
        UserManager.DISALLOW_USER_SWITCH to true,
        UserManager.DISALLOW_CONFIG_VPN to true,
        UserManager.DISALLOW_CONFIG_PRIVATE_DNS to true,
        // La zona Wi-Fi / anclaje la reenvía el sistema SIN pasar por la VPN: una laptop
        // conectada al celular tendría internet completo. Bloqueada siempre.
        UserManager.DISALLOW_CONFIG_TETHERING to true,
        UserManager.DISALLOW_SET_WALLPAPER to false,
        UserManager.DISALLOW_CONFIG_LOCALE to false,
        // El Perfil 2 necesita poder agregar la cuenta de Google desde Ajustes > Cuentas.
        UserManager.DISALLOW_MODIFY_ACCOUNTS to false,
        UserManager.DISALLOW_APPS_CONTROL to false,
        UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA to false
    )

    /** Restricciones de instalación que controla el interruptor "PIN para instalar APK". */
    val INSTALL_RESTRICTIONS: List<String> = listOf(
        UserManager.DISALLOW_INSTALL_APPS,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES
    )

    /**
     * Interruptores comunes. Incluye la REGLA FIJA de navegadores: `browsersSuspended` +
     * bloqueo inteligente de WebView/IAB encendido sin simulación (modo estricto).
     * `systemWebViewSuspended` queda en `false` a propósito: suspender el proveedor de
     * WebView rompería el RENDERIZADO (el cuerpo de los mails de Gmail).
     */
    private val COMMON_SWITCHES: Map<String, Boolean> = mapOf(
        "browsersSuspended" to true,
        "systemWebViewSuspended" to false,
        "iabFinderEnabled" to true,
        "iabFinderSimulation" to false,
        "playStoreAppBlocked" to true,
        "playStoreAccessibilityBlocked" to true,
        "playStoreOpenNoImages" to false,
        "adBlockingEnabled" to true,
        "gifsBlocked" to true,
        "whatsappBlockStatus" to true,
        "whatsappBlockChannels" to true,
        "blockPopularRestricted" to true,
        "googleAccountWebBlocked" to true,
        "captivePortalGuard" to true,
        "captivePortalCoverImages" to true,
        "contactPhotoPickerBlocked" to true,
        "geminiMessagesBlocked" to true,
        "nivutLauncherEnabled" to false,
        "hideSuspendedApps" to true,
        "accessibilityProtection" to true,
        "accBounceSettings" to true,
        "accNag" to true,
        "bootGateEnabled" to true,
        "bootGateWaitAccessibility" to true,
        "accSuspendAll" to true,
        "kioskLockTask" to false,
        "nokiaKeypadMode" to false,
        "nokiaTouchEnabled" to true,
        // El corte de internet NO usa el proxy global (rompería a las apps permitidas):
        // lo hace la VPN según `networkMode`. Ver InternetAccessPolicy.
        "internetBlocked" to false,
        "cameraDisabled" to false,
        "screenCaptureBlocked" to false,
        "statusBarDisabled" to false,
        "persistentNotificationsEnabled" to false,
        "keyguardDisabled" to false
    )

    /**
     * En los perfiles que cortan internet, Play services sale sin filtro DNS (Perfil 2)
     * y aloja "Gestionar tu cuenta de Google" con el historial adentro: el modo ESTRICTO
     * rebota esa pantalla entera por Accesibilidad. El alta de cuenta (MinuteMaid,
     * signin, authzen = verificación en 2 pasos) queda exceptuada. Ver GoogleAccountWebPolicy.
     */
    private val OFFLINE_SWITCHES: Map<String, Boolean> = COMMON_SWITCHES + mapOf(
        "googleAccountBlockStrict" to true
    )

    /** En la gracia todo pasa por el filtro DNS: alcanza con el modo normal. */
    private val GRACE_SWITCHES: Map<String, Boolean> = COMMON_SWITCHES + mapOf(
        "googleAccountBlockStrict" to false
    )

    private val NO_INTERNET = MasterProfile(
        id = PROFILE_NO_INTERNET,
        labelRes = R.string.profile_1_label,
        summaryRes = R.string.profile_1_summary,
        warningRes = R.string.profile_1_warning,
        restrictions = ANTI_TAMPER,
        switches = OFFLINE_SWITCHES,
        storeMode = PlayStoreCatalog.MODE_CLOSED,
        iabMode = EmbeddedBrowserDetector.MODE_STRICT,
        network = NetworkMode.NONE,
        allowGoogleAccount = false,
        selectable = true
    )

    private val SELECTED_APPS = MasterProfile(
        id = PROFILE_SELECTED_APPS,
        labelRes = R.string.profile_2_label,
        summaryRes = R.string.profile_2_summary,
        warningRes = R.string.profile_2_warning,
        restrictions = ANTI_TAMPER,
        switches = OFFLINE_SWITCHES,
        storeMode = PlayStoreCatalog.MODE_CLOSED,
        iabMode = EmbeddedBrowserDetector.MODE_STRICT,
        network = NetworkMode.ALLOWLIST,
        allowGoogleAccount = true,
        selectable = true
    )

    private val GRACE = MasterProfile(
        id = PROFILE_GRACE,
        labelRes = R.string.profile_grace_label,
        summaryRes = R.string.profile_grace_summary,
        warningRes = null,
        restrictions = ANTI_TAMPER,
        switches = GRACE_SWITCHES,
        storeMode = PlayStoreCatalog.MODE_LITE,
        iabMode = EmbeddedBrowserDetector.MODE_STRICT,
        network = NetworkMode.OPEN,
        allowGoogleAccount = true,
        selectable = false
    )

    /** Todos los perfiles, en el orden en que se muestran. */
    val ALL: List<MasterProfile> = listOf(NO_INTERNET, SELECTED_APPS, GRACE)

    /** Los que el usuario puede elegir (con PIN). */
    val SELECTABLE: List<MasterProfile> = ALL.filter { it.selectable }

    /** Normaliza un id guardado o recibido: los ids viejos se migran ([LEGACY_IDS]). */
    fun canonicalId(id: String?): String? {
        if (id.isNullOrBlank()) return null
        return LEGACY_IDS[id] ?: id
    }

    fun byId(id: String?): MasterProfile? {
        val canonical = canonicalId(id) ?: return null
        return ALL.firstOrNull { it.id == canonical }
    }

    fun isSelectable(id: String?): Boolean = byId(id)?.selectable == true

    /**
     * Perfil que aplica el alta por QR: el que pida el QR si es uno elegible con su id
     * NUEVO; cualquier otra cosa (ausente, viejo o desconocido) arranca la gracia.
     */
    fun provisioningProfileFor(requested: String?): String =
        if (!requested.isNullOrBlank() && SELECTABLE.any { it.id == requested }) requested
        else PROFILE_GRACE

    /**
     * Valor por omisión del interruptor "Pedir PIN para instalar APK sin conexión": **SÍ**.
     *
     * Un APK sin conexión no trae internet (no está en la lista y la VPN lo corta), pero
     * puede traer contenido empaquetado sin filtrar (videos, juegos, imágenes) o
     * herramientas que intenten salir por otro lado. En una app de filtrado lo
     * conservador es que instalar requiera a quien tiene el PIN; quien quiera libertad
     * lo apaga una vez, con el PIN.
     */
    const val DEFAULT_OFFLINE_INSTALL_REQUIRES_PIN = true

    /**
     * ¿Quedan bloqueadas las restricciones de instalación? Gracia: nunca (es para
     * instalar). Perfiles que cortan internet: según el interruptor de PIN.
     */
    fun installRestrictionsBlocked(profile: MasterProfile, offlineInstallRequiresPin: Boolean): Boolean =
        profile.blocksInternet && offlineInstallRequiresPin

    /**
     * Arma el objeto `data` del perfil para `importPolicyPresetJson`. Función pura.
     *
     * @param offlineInstallRequiresPin interruptor "Pedir PIN para instalar APK". Con PIN,
     *   `DISALLOW_INSTALL_APPS`/`DISALLOW_INSTALL_UNKNOWN_SOURCES` quedan puestas y se
     *   instala abriendo la ventana temporal de instalación (que pide el PIN).
     * @return el objeto `data`, o `null` si el id no existe.
     */
    @JvmOverloads
    fun buildData(
        profileId: String?,
        incluirPostAlta: Boolean = true,
        offlineInstallRequiresPin: Boolean = DEFAULT_OFFLINE_INSTALL_REQUIRES_PIN
    ): JSONObject? {
        val profile = byId(profileId) ?: return null
        val data = JSONObject()

        val restrictionsObj = JSONObject()
        for ((key, value) in profile.restrictions) {
            if (!incluirPostAlta && value && key in POST_ALTA) continue
            restrictionsObj.put(key, value)
        }
        val installBlocked = installRestrictionsBlocked(profile, offlineInstallRequiresPin)
        for (key in INSTALL_RESTRICTIONS) restrictionsObj.put(key, installBlocked)
        data.put("restrictions", restrictionsObj)

        for ((key, value) in profile.switches) data.put(key, value)
        profile.storeMode?.let { data.put("playStoreMode", it) }
        profile.iabMode?.let { data.put("iabFinderMode", it) }
        data.put("networkMode", profile.network.key)
        data.put("googleAccountInternet", profile.allowGoogleAccount)
        return data
    }

    fun pendientesDeAlta(profileId: String?): Set<String> =
        byId(profileId)?.postAlta ?: emptySet()

    fun presetNameFor(profileId: String?): String =
        byId(profileId)?.label ?: AppText.get(R.string.profile_default_name)
}

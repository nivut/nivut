package org.nivut.app.mdm

import org.nivut.app.mdm.EnrollmentProfiles.NetworkMode

/**
 * InternetAccessPolicy — QUÉ APPS TIENEN INTERNET EN CADA PERFIL (puro, sin Android).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * CÓMO SE CORTA INTERNET
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * En los perfiles que cortan internet (`NONE` / `ALLOWLIST`) la VPN de Nivut pasa de
 * "túnel solo-DNS" a **túnel completo** (rutas 0.0.0.0/0 y ::/0). El lector del túnel
 * ya descartaba todo lo que no es DNS, así que el tráfico de las apps cubiertas no sale
 * a ningún lado, y sus consultas DNS reciben respuesta de bloqueo al instante. Es un
 * agujero negro por diseño: no hay reenvío TCP en el proceso, no hay costo de batería.
 *
 * Las apps que SÍ tienen internet se sacan del túnel con `addDisallowedApplication`
 * ([TunnelPlan.excludedPackages]) y usan la red física directamente. En Android 10+
 * además se prende el "lockdown" de la VPN siempre activa con esas mismas apps en el
 * `lockdownAllowlist`: si la VPN se cae, las apps cubiertas siguen sin red (falla
 * cerrado) y las permitidas siguen andando.
 *
 * En `OPEN` (gracia) el túnel vuelve a ser solo-DNS, sin lockdown, como siempre.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * LO QUE SIEMPRE QUEDA AFUERA DEL TÚNEL
 * ─────────────────────────────────────────────────────────────────────────────
 *
 *  · Nivut (es la propia VPN; resuelve el DNS hacia afuera).
 *  · Telefonía del sistema ([TELEPHONY_PACKAGES]): llamadas, SMS/MMS, VoLTE/VoWiFi. El
 *    tráfico IMS normalmente va por su propia red y no lo toca la VPN, pero sacarlos es
 *    gratis (no tienen navegador) y evita depender de cada fabricante.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * PLAY SERVICES (gms/gsf) EN EL PERFIL 2 — EL COMPROMISO
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Agregar una cuenta de Google (accounts.google.com con verificación en 2 pasos) y
 * sincronizar Gmail lo hace Play services (`com.google.android.gms`, que comparte UID
 * con `com.google.android.gsf`). Una app fuera del túnel sale SIN el filtro DNS, y
 * dentro de gms vive "Gestionar tu cuenta de Google" (`accountsettings`), con Mi
 * Actividad y el historial de YouTube: en la gracia esas páginas las corta el DNS
 * (myactivity.google.com, etc.), pero con gms afuera el DNS ya no las ve.
 *
 * Por eso, en los perfiles que cortan internet, `googleAccountBlockStrict = true`: la
 * Accesibilidad rebota la pantalla ENTERA de "Gestionar tu cuenta" (y Ajustes > Google,
 * ayuda de Google, etc.), y deja pasar SOLO el alta de cuenta (MinuteMaid / signin /
 * authzen). Ver `GoogleAccountWebPolicy`. El costo: la cuenta no se administra desde el
 * equipo (sí desde una computadora). Y si la Accesibilidad está caída, `accSuspendAll`
 * suspende las apps. En el Perfil 1 gms queda adentro del túnel: no hay cuenta.
 */
object InternetAccessPolicy {

    const val PKG_GMS = "com.google.android.gms"
    const val PKG_GSF = "com.google.android.gsf"

    /** Lo mínimo para agregar una cuenta de Google y sincronizar (Perfil 2). */
    val GOOGLE_ACCOUNT_PACKAGES: Set<String> = linkedSetOf(PKG_GMS, PKG_GSF)

    /**
     * Telefonía del sistema. Algunos son de un fabricante u otro; los que no existen en
     * el equipo el sistema los saltea (y la allowlist de lockdown se filtra a instalados).
     */
    val TELEPHONY_PACKAGES: Set<String> = linkedSetOf(
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.providers.telephony",
        "com.android.mms.service",
        "com.android.ims",
        "com.android.iwlan",
        "com.google.android.iwlan",
        "com.shannon.imsservice",
        "com.sec.imsservice",
        "com.sec.epdg",
        "org.codeaurora.ims",
        "com.qualcomm.qti.ims",
        "com.mediatek.ims"
    )

    /**
     * Android Auto: el inalámbrico necesita la Wi-Fi del auto (ver el comentario largo en
     * `NivutVpnService`). Solo se saca del túnel cuando hay apps con internet (Perfil 2 /
     * gracia), que es cuando sirve (Waze en el auto). En el Perfil 1 queda adentro.
     */
    const val PKG_ANDROID_AUTO = "com.google.android.projection.gearhead"

    /**
     * Nunca pueden entrar a la lista de internet, aunque las elija el usuario: son
     * navegadores, proveedores de WebView o la app de Google (búsqueda web). Se suma a la
     * lista dinámica de navegadores instalados que calcula PolicyManager.
     */
    val FORBIDDEN_PACKAGES: Set<String> = linkedSetOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.google.android.apps.chrome",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.focus",
        "org.mozilla.klar",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.opera.gx",
        "com.microsoft.emmx",
        "com.sec.android.app.sbrowser",
        "com.brave.browser",
        "com.duckduckgo.mobile.android",
        "com.android.browser",
        "com.UCMobile.intl",
        "com.kiwibrowser.browser",
        "com.vivaldi.browser",
        "com.mi.globalbrowser",
        "com.android.htmlviewer",
        "com.google.android.webview",
        "com.android.webview",
        "com.google.android.googlequicksearchbox"
    )

    /** Resultado: cómo se arma el túnel. */
    data class TunnelPlan(
        /** `true` = rutas completas: todo lo que no esté excluido queda sin internet. */
        val fullBlock: Boolean,
        /** Paquetes fuera del túnel (con internet directo). */
        val excludedPackages: Set<String>,
        /** Lockdown de la VPN siempre activa (Android 10+). */
        val lockdown: Boolean
    )

    /** ¿Se puede poner este paquete en la lista de internet? */
    fun isAllowedInList(packageName: String, ownPackage: String, dynamicBrowsers: Set<String> = emptySet()): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || !PACKAGE_REGEX.matches(pkg)) return false
        if (pkg == ownPackage) return false
        if (pkg in FORBIDDEN_PACKAGES || pkg in dynamicBrowsers) return false
        return true
    }

    private val PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    /**
     * Arma el plan del túnel.
     *
     * @param mode            modo de red del perfil aplicado.
     * @param userList        lista de internet del usuario (Perfil 2).
     * @param allowGoogleAccount si el perfil deja internet a gms/gsf.
     * @param ownPackage      paquete de Nivut.
     * @param dynamicBrowsers navegadores detectados en el equipo (nunca se excluyen).
     */
    fun plan(
        mode: NetworkMode,
        userList: Collection<String>,
        allowGoogleAccount: Boolean,
        ownPackage: String,
        dynamicBrowsers: Set<String> = emptySet()
    ): TunnelPlan {
        val excluded = LinkedHashSet<String>()
        excluded.add(ownPackage)
        when (mode) {
            NetworkMode.OPEN -> {
                excluded.add(PKG_ANDROID_AUTO)
                return TunnelPlan(fullBlock = false, excludedPackages = excluded, lockdown = false)
            }
            NetworkMode.NONE -> {
                excluded.addAll(TELEPHONY_PACKAGES)
            }
            NetworkMode.ALLOWLIST -> {
                excluded.addAll(TELEPHONY_PACKAGES)
                excluded.add(PKG_ANDROID_AUTO)
                for (pkg in userList) {
                    if (isAllowedInList(pkg, ownPackage, dynamicBrowsers)) excluded.add(pkg.trim())
                }
                if (allowGoogleAccount) excluded.addAll(GOOGLE_ACCOUNT_PACKAGES)
            }
        }
        return TunnelPlan(fullBlock = true, excludedPackages = excluded, lockdown = true)
    }

    /**
     * La lista efectiva del Perfil 2: la guardada por el usuario, o la de fábrica (Gmail y
     * Waze) si todavía no se inicializó. Una lista guardada VACÍA es válida (el usuario
     * sacó todo) y se respeta.
     */
    fun effectiveUserList(stored: Set<String>?, initialized: Boolean): Set<String> =
        if (!initialized || stored == null) EnrollmentProfiles.DEFAULT_INTERNET_APPS else stored
}

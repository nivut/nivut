package org.nivut.app.security

/**
 * PinGatePolicy — QUÉ ACCIONES PIDEN EL PIN (puro, sin Android).
 *
 * El panel ya se abre con el PIN, pero estas acciones lo vuelven a pedir en el
 * momento, aunque la sesión esté abierta: son las que abren internet o la instalación
 * de apps, y una sesión olvidada abierta no debería alcanzar para hacerlas.
 *
 * Reglas (decididas por el dueño):
 *  · Agregar o quitar una app de la lista de internet → SIEMPRE PIN.
 *  · Elegir o cambiar de perfil, terminar la gracia antes de tiempo → SIEMPRE PIN.
 *  · Cambiar el interruptor "Pedir PIN para instalar APK" → SIEMPRE PIN (si no, el
 *    interruptor no protegería nada).
 *  · Instalar un APK sin conexión → PIN solo si el interruptor está encendido.
 */
object PinGatePolicy {

    enum class Action {
        ADD_INTERNET_APP,
        REMOVE_INTERNET_APP,
        CHOOSE_PROFILE,
        END_GRACE_NOW,
        TOGGLE_INSTALL_PIN_SWITCH,
        INSTALL_OFFLINE_APK
    }

    /**
     * @param offlineInstallRequiresPin valor actual del interruptor de instalación.
     * @param inGrace durante la gracia la instalación está libre (es para eso).
     */
    fun requiresPin(action: Action, offlineInstallRequiresPin: Boolean, inGrace: Boolean = false): Boolean =
        when (action) {
            Action.ADD_INTERNET_APP,
            Action.REMOVE_INTERNET_APP,
            Action.CHOOSE_PROFILE,
            Action.END_GRACE_NOW,
            Action.TOGGLE_INSTALL_PIN_SWITCH -> true
            Action.INSTALL_OFFLINE_APK -> !inGrace && offlineInstallRequiresPin
        }
}

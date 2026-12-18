package org.nivut.app.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nivut.app.security.PinGatePolicy.Action

class PinGatePolicyTest {

    @Test
    fun listaDeInternet_siemprePidePin() {
        for (sw in listOf(true, false)) for (grace in listOf(true, false)) {
            assertTrue(PinGatePolicy.requiresPin(Action.ADD_INTERNET_APP, sw, grace))
            assertTrue(PinGatePolicy.requiresPin(Action.REMOVE_INTERNET_APP, sw, grace))
        }
    }

    @Test
    fun perfil_gracia_eInterruptor_siemprePidenPin() {
        for (sw in listOf(true, false)) for (grace in listOf(true, false)) {
            assertTrue(PinGatePolicy.requiresPin(Action.CHOOSE_PROFILE, sw, grace))
            assertTrue(PinGatePolicy.requiresPin(Action.END_GRACE_NOW, sw, grace))
            assertTrue(PinGatePolicy.requiresPin(Action.TOGGLE_INSTALL_PIN_SWITCH, sw, grace))
        }
    }

    @Test
    fun instalarApk_soloConElInterruptor_yLibreEnLaGracia() {
        assertTrue(PinGatePolicy.requiresPin(Action.INSTALL_OFFLINE_APK, offlineInstallRequiresPin = true, inGrace = false))
        assertFalse(PinGatePolicy.requiresPin(Action.INSTALL_OFFLINE_APK, offlineInstallRequiresPin = false, inGrace = false))
        assertFalse(PinGatePolicy.requiresPin(Action.INSTALL_OFFLINE_APK, offlineInstallRequiresPin = true, inGrace = true))
    }
}

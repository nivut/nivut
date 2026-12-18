package org.nivut.app.mdm

import android.os.UserManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nivut.app.mdm.EnrollmentProfiles.NetworkMode

/** Definición de los perfiles 1/2 y de la gracia (datos puros, sin JSON ni Android). */
class EnrollmentProfilesTest {

    private val p1 get() = EnrollmentProfiles.byId(EnrollmentProfiles.PROFILE_NO_INTERNET)!!
    private val p2 get() = EnrollmentProfiles.byId(EnrollmentProfiles.PROFILE_SELECTED_APPS)!!
    private val grace get() = EnrollmentProfiles.byId(EnrollmentProfiles.PROFILE_GRACE)!!

    @Test
    fun hayExactamenteDosPerfilesElegibles_yLaGraciaNoLoEs() {
        assertEquals(
            listOf(EnrollmentProfiles.PROFILE_NO_INTERNET, EnrollmentProfiles.PROFILE_SELECTED_APPS),
            EnrollmentProfiles.SELECTABLE.map { it.id }
        )
        assertFalse(grace.selectable)
        assertEquals(EnrollmentProfiles.ALL.size, EnrollmentProfiles.ALL.map { it.id }.toSet().size)
    }

    @Test
    fun perfil1_sinInternet_sinCuentaGoogle() {
        assertEquals(NetworkMode.NONE, p1.network)
        assertFalse(p1.allowGoogleAccount)
        assertTrue(p1.blocksInternet)
    }

    @Test
    fun perfil2_lista_conCuentaGoogle_yListaDeFabricaGmailYWaze() {
        assertEquals(NetworkMode.ALLOWLIST, p2.network)
        assertTrue(p2.allowGoogleAccount)
        assertEquals(setOf("com.google.android.gm", "com.waze"), EnrollmentProfiles.DEFAULT_INTERNET_APPS)
        assertEquals(false, p2.restrictions[UserManager.DISALLOW_MODIFY_ACCOUNTS])
    }

    @Test
    fun gracia_abierta() {
        assertEquals(NetworkMode.OPEN, grace.network)
        assertFalse(grace.blocksInternet)
    }

    @Test
    fun reglaFija_navegadoresBloqueadosEnTodosLosPerfilesYEnLaGracia() {
        for (p in EnrollmentProfiles.ALL) {
            assertEquals("browsersSuspended en ${p.id}", true, p.switches["browsersSuspended"])
            assertEquals("iabFinderEnabled en ${p.id}", true, p.switches["iabFinderEnabled"])
            assertEquals("iabFinderSimulation en ${p.id}", false, p.switches["iabFinderSimulation"])
            assertEquals(EmbeddedBrowserDetector.MODE_STRICT, p.iabMode)
            // Bloquear navegación, no renderizado: el proveedor de WebView NO se suspende.
            assertEquals(false, p.switches["systemWebViewSuspended"])
            // El corte de internet no usa el proxy global.
            assertEquals(false, p.switches["internetBlocked"])
        }
    }

    @Test
    fun cuentaGoogle_modoEstrictoEnLosPerfilesQueCortanInternet() {
        assertEquals(true, p1.switches["googleAccountBlockStrict"])
        assertEquals(true, p2.switches["googleAccountBlockStrict"])
        assertEquals(false, grace.switches["googleAccountBlockStrict"])
        for (p in EnrollmentProfiles.ALL) assertEquals(true, p.switches["googleAccountWebBlocked"])
    }

    @Test
    fun anclaje_yVpn_bloqueadosSiempre() {
        for (p in EnrollmentProfiles.ALL) {
            assertEquals(true, p.restrictions[UserManager.DISALLOW_CONFIG_TETHERING])
            assertEquals(true, p.restrictions[UserManager.DISALLOW_CONFIG_VPN])
            assertEquals(true, p.restrictions[UserManager.DISALLOW_FACTORY_RESET])
        }
    }

    @Test
    fun instalacion_segunInterruptorDePin_yLibreEnLaGracia() {
        assertTrue(EnrollmentProfiles.installRestrictionsBlocked(p1, offlineInstallRequiresPin = true))
        assertFalse(EnrollmentProfiles.installRestrictionsBlocked(p1, offlineInstallRequiresPin = false))
        assertTrue(EnrollmentProfiles.installRestrictionsBlocked(p2, offlineInstallRequiresPin = true))
        assertFalse(EnrollmentProfiles.installRestrictionsBlocked(p2, offlineInstallRequiresPin = false))
        assertFalse(EnrollmentProfiles.installRestrictionsBlocked(grace, offlineInstallRequiresPin = true))
        assertTrue(EnrollmentProfiles.DEFAULT_OFFLINE_INSTALL_REQUIRES_PIN)
        for (p in EnrollmentProfiles.ALL) {
            for (r in EnrollmentProfiles.INSTALL_RESTRICTIONS) assertNull(p.restrictions[r])
        }
    }

    @Test
    fun idsViejos_seMigranAlPerfil1() {
        for (old in listOf("solo_llamadas", "kosher_estricto", "trabajo", "lite", "base_minima")) {
            assertEquals(EnrollmentProfiles.PROFILE_NO_INTERNET, EnrollmentProfiles.byId(old)?.id)
        }
        assertNull(EnrollmentProfiles.byId("inexistente"))
        assertNull(EnrollmentProfiles.byId(null))
    }

    @Test
    fun altaPorQr_soloAceptaIdsNuevosElegibles_yLoDemasArrancaLaGracia() {
        assertEquals(EnrollmentProfiles.PROFILE_SELECTED_APPS, EnrollmentProfiles.provisioningProfileFor("apps_con_internet"))
        assertEquals(EnrollmentProfiles.PROFILE_NO_INTERNET, EnrollmentProfiles.provisioningProfileFor("sin_internet"))
        assertEquals(EnrollmentProfiles.PROFILE_GRACE, EnrollmentProfiles.provisioningProfileFor("kosher_estricto"))
        assertEquals(EnrollmentProfiles.PROFILE_GRACE, EnrollmentProfiles.provisioningProfileFor(null))
        assertEquals(EnrollmentProfiles.PROFILE_GRACE, EnrollmentProfiles.provisioningProfileFor("gracia"))
    }

    @Test
    fun ningunPerfilBloqueaElAltaPorQr() {
        for (p in EnrollmentProfiles.ALL) assertTrue(EnrollmentProfiles.pendientesDeAlta(p.id).isEmpty())
    }

    @Test
    fun networkMode_claves() {
        for (m in NetworkMode.entries) assertEquals(m, NetworkMode.fromKey(m.key))
        assertNull(NetworkMode.fromKey("x"))
        assertNull(NetworkMode.fromKey(null))
    }
}

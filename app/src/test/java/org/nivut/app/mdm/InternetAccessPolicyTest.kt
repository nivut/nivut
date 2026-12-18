package org.nivut.app.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nivut.app.mdm.EnrollmentProfiles.NetworkMode

class InternetAccessPolicyTest {

    private val own = "org.nivut.app"

    @Test
    fun gracia_tunelSoloDns_sinLockdown() {
        val plan = InternetAccessPolicy.plan(NetworkMode.OPEN, listOf("com.waze"), true, own)
        assertFalse(plan.fullBlock)
        assertFalse(plan.lockdown)
        assertTrue(own in plan.excludedPackages)
        assertFalse("com.waze" in plan.excludedPackages)
        assertFalse(InternetAccessPolicy.PKG_GMS in plan.excludedPackages)
    }

    @Test
    fun perfil1_tunelCompleto_soloNivutYTelefoniaAfuera() {
        val plan = InternetAccessPolicy.plan(NetworkMode.NONE, listOf("com.waze", "com.google.android.gm"), true, own)
        assertTrue(plan.fullBlock)
        assertTrue(plan.lockdown)
        assertEquals(setOf(own) + InternetAccessPolicy.TELEPHONY_PACKAGES, plan.excludedPackages)
    }

    @Test
    fun perfil2_listaMasGmsGsf_yNuncaNavegadores() {
        val plan = InternetAccessPolicy.plan(
            NetworkMode.ALLOWLIST,
            listOf("com.waze", "com.google.android.gm", "com.android.chrome", "com.otro.navegador", "basura"),
            allowGoogleAccount = true,
            ownPackage = own,
            dynamicBrowsers = setOf("com.otro.navegador")
        )
        assertTrue(plan.fullBlock)
        assertTrue(plan.lockdown)
        assertTrue("com.waze" in plan.excludedPackages)
        assertTrue("com.google.android.gm" in plan.excludedPackages)
        assertTrue(InternetAccessPolicy.PKG_GMS in plan.excludedPackages)
        assertTrue(InternetAccessPolicy.PKG_GSF in plan.excludedPackages)
        assertTrue(InternetAccessPolicy.PKG_ANDROID_AUTO in plan.excludedPackages)
        assertTrue(plan.excludedPackages.containsAll(InternetAccessPolicy.TELEPHONY_PACKAGES))
        assertFalse("com.android.chrome" in plan.excludedPackages)
        assertFalse("com.otro.navegador" in plan.excludedPackages)
        assertFalse("basura" in plan.excludedPackages)
    }

    @Test
    fun perfil2_sinCuentaGoogle_noSacaGms() {
        val plan = InternetAccessPolicy.plan(NetworkMode.ALLOWLIST, listOf("com.waze"), false, own)
        assertFalse(InternetAccessPolicy.PKG_GMS in plan.excludedPackages)
    }

    @Test
    fun listaPermitida_rechazaNavegadoresWebViewGoogleAppYNivut() {
        for (pkg in listOf(
            "com.android.chrome", "org.mozilla.firefox", "com.sec.android.app.sbrowser",
            "com.google.android.webview", "com.google.android.googlequicksearchbox", own, "", "sinpuntos"
        )) {
            assertFalse(pkg, InternetAccessPolicy.isAllowedInList(pkg, own))
        }
        assertTrue(InternetAccessPolicy.isAllowedInList("com.bnhp.payments.paymentsapp", own))
    }

    @Test
    fun listaEfectiva_deFabricaHastaQueElUsuarioLaToca() {
        assertEquals(EnrollmentProfiles.DEFAULT_INTERNET_APPS, InternetAccessPolicy.effectiveUserList(null, false))
        assertEquals(EnrollmentProfiles.DEFAULT_INTERNET_APPS, InternetAccessPolicy.effectiveUserList(setOf("x.y"), false))
        assertEquals(emptySet<String>(), InternetAccessPolicy.effectiveUserList(emptySet(), true))
        assertEquals(setOf("com.waze"), InternetAccessPolicy.effectiveUserList(setOf("com.waze"), true))
    }
}

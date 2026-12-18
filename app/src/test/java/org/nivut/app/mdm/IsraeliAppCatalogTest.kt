package org.nivut.app.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IsraeliAppCatalogTest {

    @Test
    fun paquetesUnicos_validos_yNingunoProhibido() {
        val pkgs = IsraeliAppCatalog.SUGGESTIONS.map { it.packageName }
        assertEquals(pkgs.size, pkgs.toSet().size)
        for (p in pkgs) assertTrue(p, InternetAccessPolicy.isAllowedInList(p, "org.nivut.app"))
    }

    @Test
    fun cubreLasCategoriasPedidas() {
        val labels = IsraeliAppCatalog.SUGGESTIONS.joinToString(" ") { it.label }
        for (want in listOf("Bit", "PayBox", "Pepper", "Hapoalim", "Leumi", "Discount", "Mizrahi",
            "First International", "Mercantile", "Yahav", "Max", "Isracard", "Cal", "Clalit", "Maccabi",
            "Meuhedet", "Leumit", "Moovit", "Rav-Kav", "Gett", "Pango", "Cellopark", "Israel Post",
            "gov.il", "Israel Railways")) {
            assertTrue(want, labels.contains(want))
        }
    }

    @Test
    fun noIncluyeGmailNiWaze_queYaVienenDeFabrica() {
        val pkgs = IsraeliAppCatalog.SUGGESTIONS.map { it.packageName }
        assertFalse(EnrollmentProfiles.PKG_GMAIL in pkgs)
        assertFalse(EnrollmentProfiles.PKG_WAZE in pkgs)
        assertEquals(IsraeliAppCatalog.SUGGESTIONS.size - 1,
            IsraeliAppCatalog.notYetIn(listOf("com.tranzmate")).size)
    }
}

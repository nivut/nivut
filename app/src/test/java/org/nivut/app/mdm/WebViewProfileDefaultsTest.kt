package org.nivut.app.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewProfileDefaultsTest {

    @Test
    fun defaultProfileBlockedPackagesIncluyeWazeConReglasCore() {
        val pkgs = WebViewPolicy.DEFAULT_PROFILE_BLOCKED_PACKAGES
        assertTrue(pkgs.contains("com.waze"))
        for (pkg in pkgs) {
            assertNotNull("Falta CORE_DOMAINS en WebViewPolicy para $pkg", WebViewPolicy.getCoreDomainsFor(pkg))
        }
    }

    @Test
    fun liberarPropiedadEnTiendasConservaBloqueoWaze() {
        val waze = "com.waze"
        val ownedAfterRelease = emptySet<String>()
        val currentlyBlocked = setOf(waze)

        // Cuando ninguna tienda tiene ownership sobre Waze, reconciliar sin pedir "noweb"
        // jamás desbloquea Waze.
        val playPlan = PlayStoreCatalog.planWebBlocks(
            desired = emptySet(),
            currentlyBlocked = currentlyBlocked,
            owned = ownedAfterRelease
        )
        assertFalse(playPlan.toUnblock.contains(waze))
    }
}

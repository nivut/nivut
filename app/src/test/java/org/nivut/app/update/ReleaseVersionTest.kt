package org.nivut.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseVersionTest {

    @Test fun parseaTagsDeGitHub() {
        assertEquals(ReleaseVersion(1, 2, 3), ReleaseVersion.parse("v1.2.3"))
        assertEquals(ReleaseVersion(1, 2, 3), ReleaseVersion.parse("1.2.3"))
        assertEquals(ReleaseVersion(1, 2, 0), ReleaseVersion.parse("V1.2"))
        assertEquals(ReleaseVersion(2, 0, 0), ReleaseVersion.parse(" v2 "))
        assertEquals(ReleaseVersion(1, 2, 3), ReleaseVersion.parse("v1.2.3-beta.1"))
        assertEquals(ReleaseVersion(1, 2, 3), ReleaseVersion.parse("1.2.3+build5"))
    }

    @Test fun ilegiblesDevuelvenNull() {
        assertNull(ReleaseVersion.parse(null))
        assertNull(ReleaseVersion.parse(""))
        assertNull(ReleaseVersion.parse("latest"))
        assertNull(ReleaseVersion.parse("v1.x.3"))
        assertNull(ReleaseVersion.parse("1.2.3.4"))
        assertNull(ReleaseVersion.parse("-1.0.0"))
    }

    @Test fun comparaNumericamenteNoComoTexto() {
        assertTrue(ReleaseVersion.isNewer("v1.10.0", "1.9.9"))
        assertTrue(ReleaseVersion.isNewer("v1.0.1", "1.0.0"))
        assertTrue(ReleaseVersion.isNewer("v2.0.0", "1.99.99"))
        assertFalse(ReleaseVersion.isNewer("v1.0.0", "1.0.0"))
        assertFalse(ReleaseVersion.isNewer("v0.9.0", "1.0.0"))
        assertFalse(ReleaseVersion.isNewer("v1.0", "1.0.0"))
    }

    @Test fun nadaIlegibleSeConsideraMasNuevo() {
        assertFalse(ReleaseVersion.isNewer("nightly", "1.0.0"))
        assertFalse(ReleaseVersion.isNewer("v9.9.9", null))
        assertFalse(ReleaseVersion.isNewer(null, "1.0.0"))
    }
}

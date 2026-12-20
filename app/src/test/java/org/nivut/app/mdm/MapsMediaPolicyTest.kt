package org.nivut.app.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the EXACT Google CDN subdomains blocked for Maps photos / Street View. The whole point of
 * this policy is surgical DNS blocking: a more specific FORCE_BLOCK rule beats the ALLOW of the
 * parent domain, so we must block only these leaf hosts and NEVER the shared parents
 * (`googleusercontent.com`, `googleapis.com`, `ggpht.com`, `google.com`), which would break Maps
 * tiles, routing and countless other apps.
 */
class MapsMediaPolicyTest {

    private val hostRegex =
        Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$")

    private val sharedParents = setOf(
        "googleusercontent.com",
        "googleapis.com",
        "ggpht.com",
        "google.com",
        "com"
    )

    @Test
    fun `block list matches the documented exact hosts`() {
        val expected = listOf(
            "lh3.googleusercontent.com",
            "lh4.googleusercontent.com",
            "lh5.googleusercontent.com",
            "lh6.googleusercontent.com",
            "geo0.ggpht.com",
            "geo1.ggpht.com",
            "geo2.ggpht.com",
            "geo3.ggpht.com",
            "streetviewpixels-pa.googleapis.com",
            "cbks0.google.com",
            "cbks1.google.com"
        )
        assertEquals(expected, MapsMediaPolicy.BLOCK_DOMAINS)
    }

    @Test
    fun `every entry is a valid lowercase multi-label host`() {
        for (d in MapsMediaPolicy.BLOCK_DOMAINS) {
            assertEquals("must be lowercase: $d", d.lowercase(), d)
            assertTrue("invalid host: $d", hostRegex.matches(d))
            assertTrue("must be a subdomain, not a bare domain: $d", d.count { it == '.' } >= 2)
        }
    }

    @Test
    fun `never blocks a shared parent domain wholesale`() {
        for (d in MapsMediaPolicy.BLOCK_DOMAINS) {
            assertFalse("must not block the parent $d", d in sharedParents)
        }
        // And each leaf is strictly a child of a shared parent, not the parent itself.
        assertTrue(MapsMediaPolicy.BLOCK_DOMAINS.any { it.endsWith(".googleusercontent.com") })
        assertTrue(MapsMediaPolicy.BLOCK_DOMAINS.any { it.endsWith(".ggpht.com") })
        assertTrue(MapsMediaPolicy.BLOCK_DOMAINS.any { it.endsWith(".googleapis.com") })
        assertTrue(MapsMediaPolicy.BLOCK_DOMAINS.any { it.endsWith(".google.com") })
    }

    @Test
    fun `has no duplicates`() {
        val list = MapsMediaPolicy.BLOCK_DOMAINS
        assertEquals(list.size, list.toSet().size)
    }
}

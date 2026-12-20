package org.nivut.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure checks for the HaGeZi auto-update subsystem: the category download URLs are well-formed and
 * distinct, and — most importantly — the SAFE-FALLBACK rule. A download that parses to too few
 * domains (empty, truncated or garbage) must be rejected so the previous cache is kept and
 * protection never drops. Anything touching the network, WorkManager or storage is out of scope
 * here (it needs an instrumented device).
 */
class HageziListManagerTest {

    // ── Category wiring ──────────────────────────────────────────────────────

    @Test
    fun `every category points at a well-formed hagezi wildcard onlydomains url`() {
        val prefix = "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/"
        for (c in HageziListManager.Category.values()) {
            assertTrue("must be https raw github: ${c.url}", c.url.startsWith(prefix))
            assertTrue("must be an onlydomains file: ${c.url}", c.url.endsWith("-onlydomains.txt"))
        }
    }

    @Test
    fun `category ids, pref keys and cache names are all unique`() {
        val cats = HageziListManager.Category.values()
        assertEquals(cats.size, cats.map { it.id }.toSet().size)
        assertEquals(cats.size, cats.map { it.prefKey }.toSet().size)
        assertEquals(cats.size, cats.map { it.cacheName }.toSet().size)
        // Pref keys are namespaced so they never collide with other switches.
        assertTrue(cats.all { it.prefKey.startsWith("hagezi_cat_") })
    }

    @Test
    fun `master key is the stable value AdBlocker gates on`() {
        assertEquals("hagezi_auto_update_enabled", HageziListManager.MASTER_KEY)
    }

    // ── Safe-fallback validation ─────────────────────────────────────────────

    @Test
    fun `accepts a healthy body and strips comments and junk`() {
        val n = HageziListManager.MIN_DOMAINS_PER_LIST + 10
        val lines = buildList {
            add("# HaGeZi test list")
            add("! adblock-style comment")
            add("")
            add("   ")
            add("0.0.0.0 localhost")          // dropped by parseHostLine
            add("not a domain at all $$$")     // dropped
            for (i in 0 until n) add("ads$i.example-tracker.com")
            add("*.wildcard.example.net")      // normalized to wildcard.example.net
            add("||pipes.example.org^")        // normalized to pipes.example.org
        }
        val result = HageziListManager.validateDownloadedLines(lines.asSequence())
        assertNotNull(result)
        // Only the real domains survive: the n generated + the two normalized ones.
        assertEquals(n + 2, result!!.size)
        assertTrue(result.contains("wildcard.example.net"))
        assertTrue(result.contains("pipes.example.org"))
        assertTrue(result.none { it.startsWith("#") || it.contains(' ') })
    }

    @Test
    fun `rejects an empty body (keeps previous cache)`() {
        assertNull(HageziListManager.validateDownloadedLines(emptySequence()))
    }

    @Test
    fun `rejects a body of only comments and garbage`() {
        val lines = listOf(
            "# just a header",
            "! another comment",
            "<html>404 Not Found</html>",
            "    ",
            "0.0.0.0"
        )
        assertNull(HageziListManager.validateDownloadedLines(lines.asSequence()))
    }

    @Test
    fun `rejects a truncated body just below the minimum`() {
        val tooFew = (0 until HageziListManager.MIN_DOMAINS_PER_LIST - 1)
            .map { "ads$it.example.com" }
        assertNull(HageziListManager.validateDownloadedLines(tooFew.asSequence()))

        val justEnough = (0 until HageziListManager.MIN_DOMAINS_PER_LIST)
            .map { "ads$it.example.com" }
        assertNotNull(HageziListManager.validateDownloadedLines(justEnough.asSequence()))
    }
}

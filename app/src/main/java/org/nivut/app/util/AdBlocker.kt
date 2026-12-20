package org.nivut.app.util

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.InputStreamReader

object AdBlocker {

    @Volatile private var blockedSet: Set<String> = emptySet()
    @Volatile var isReady: Boolean = false
        private set
    @Volatile private var isLoading: Boolean = false
    @Volatile private var lastFailedLoadAtMs: Long = 0L
    private const val RETRY_COOLDOWN_MS = 60_000L
    private val WS_REGEX = Regex("\\s+")
    // Allows valid labels with internal hyphens and punycode TLDs (e.g. xn--p1ai)
    private val DOMAIN_REGEX =
        Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$")

    private const val ASSET_FILENAME = "hagezi-light.txt"
    private const val LOCAL_FILENAME = "adblock_list.txt" // Hot-swappable list built by HageziListManager

    /**
     * Literal pref keys the engine is gated on. Kept as literals (not referencing other
     * packages) because this object lives in `util` and must not depend on `update`:
     *   - "global_ad_blocking"          -> the generic ad/tracker switch (PolicyManager)
     *   - HageziListManager.MASTER_KEY  -> the HaGeZi category auto-update master switch
     * The engine must be active if EITHER is on, so turning category lists on filters
     * even when generic ad blocking is off.
     */
    private const val KEY_GLOBAL_AD_BLOCKING = "global_ad_blocking"
    private const val KEY_HAGEZI_MASTER = "hagezi_auto_update_enabled"

    /** Whether any list-based blocking is wanted right now. */
    internal fun isWanted(appContext: Context): Boolean = try {
        val p = PrefsHelper.getMdmPrefs(appContext)
        p.getBoolean(KEY_GLOBAL_AD_BLOCKING, false) || p.getBoolean(KEY_HAGEZI_MASTER, false)
    } catch (_: Exception) {
        false
    }

    /**
     * Parses a line of a hosts / blocklist file.
     * Strips inline `#` comments and adblock-syntax prefixes and validates the domain,
     * including TLDs with hyphens/punycode (`xn--...`).
     */
    internal fun parseHostLine(rawLine: String): String? {
        val line = rawLine.substringBefore('#').trim()
        if (line.isEmpty() || line.startsWith("!")) return null

        // If the line has spaces (e.g. "0.0.0.0 adserver.com"), take the domain (the last part)
        var domain = line.split(WS_REGEX).lastOrNull()?.lowercase()?.trim()
        if (domain.isNullOrEmpty()) return null

        domain = domain
            .removePrefix("||")
            .removePrefix("*.")
            .removePrefix(".")
            .substringBefore("^")
            .substringBefore("/")
            .removeSuffix(".")

        if (domain == "0.0.0.0" || domain == "127.0.0.1" || domain == "localhost") return null
        return if (DOMAIN_REGEX.matches(domain)) domain else null
    }

    /**
     * Reads and parses the active block list from disk: the hot-swappable local file
     * if present (built by HageziListManager), otherwise the bundled asset.
     */
    private fun readListFromDisk(appContext: Context): HashSet<String> {
        val localFile = File(appContext.filesDir, LOCAL_FILENAME)
        val reader: BufferedReader = if (localFile.exists()) {
            BufferedReader(FileReader(localFile))
        } else {
            BufferedReader(InputStreamReader(appContext.assets.open(ASSET_FILENAME)))
        }
        // Initial capacity ~60,000 domains to avoid resizing the set at runtime
        val parsed = HashSet<String>(60_000)
        reader.useLines { lines ->
            lines.forEach { rawLine ->
                parseHostLine(rawLine)?.let { parsed.add(it) }
            }
        }
        return parsed
    }

    /**
     * Lazily loads the blocked-domains list in the background: only if list-based
     * blocking is wanted (see [isWanted]), avoiding RAM use while off, and retries with
     * a cooldown if a previous load failed.
     */
    fun loadAsync(context: Context) {
        if (isReady || isLoading) return
        synchronized(this) {
            if (isReady || isLoading) return
            val appContext = context.applicationContext
            if (!isWanted(appContext)) return

            val now = try {
                android.os.SystemClock.elapsedRealtime()
            } catch (_: Throwable) {
                System.currentTimeMillis()
            }
            if (lastFailedLoadAtMs != 0L && now - lastFailedLoadAtMs < RETRY_COOLDOWN_MS) return

            isLoading = true
            Thread({
                try {
                    val parsed = readListFromDisk(appContext)
                    blockedSet = parsed // Atomic publication (instant switch once loaded)
                    isReady = true
                    lastFailedLoadAtMs = 0L
                    android.util.Log.i("AdBlocker", "Ad blocking list loaded: ${parsed.size} domains.")
                } catch (e: Exception) {
                    lastFailedLoadAtMs = try {
                        android.os.SystemClock.elapsedRealtime()
                    } catch (_: Throwable) {
                        System.currentTimeMillis()
                    }
                    android.util.Log.e("AdBlocker", "Error loading ad blocking list: ${e.message}")
                } finally {
                    isLoading = false
                }
            }, "NivutAdBlockerLoad").start()
        }
    }

    /**
     * Forces a fresh re-read of the list from disk and swaps it in, WITHOUT a protection
     * gap: the previously loaded set stays live until the new one is published atomically.
     * Call this after the on-disk list changes (e.g. after HageziListManager rebuilds the
     * union). Safe to call even if a load has never happened.
     */
    fun reload(context: Context) {
        val appContext = context.applicationContext
        synchronized(this) {
            if (isLoading) return
            isLoading = true
        }
        Thread({
            try {
                val parsed = readListFromDisk(appContext)
                blockedSet = parsed // Atomic publication; old set served until this line
                isReady = true
                lastFailedLoadAtMs = 0L
                android.util.Log.i("AdBlocker", "Ad blocking list reloaded: ${parsed.size} domains.")
            } catch (e: Exception) {
                android.util.Log.e("AdBlocker", "Error reloading ad blocking list: ${e.message}")
            } finally {
                isLoading = false
            }
        }, "NivutAdBlockerReload").start()
    }

    /**
     * Checks at runtime whether a queried DNS domain must be blocked.
     * Uses efficient suffix lookup in a HashSet (O(1)) so it does not slow the phone down.
     */
    fun isBlocked(domain: String): Boolean {
        if (!isReady) return false

        val clean = domain.lowercase().removeSuffix(".")
        if (clean.length < 3 || !clean.contains('.')) return false

        // 1. Direct check of the full domain
        if (blockedSet.contains(clean)) return true

        // 2. Check suffixes progressively without instantiating collections or joinToString
        var dotIndex = clean.indexOf('.')
        while (dotIndex != -1) {
            val suffix = clean.substring(dotIndex + 1)
            // Exclude if only the TLD is left (no further dot, e.g. "com")
            if (!suffix.contains('.')) {
                break
            }
            if (blockedSet.contains(suffix)) {
                return true
            }
            dotIndex = clean.indexOf('.', dotIndex + 1)
        }
        return false
    }
}

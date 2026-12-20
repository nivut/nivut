package org.nivut.app.update

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.nivut.app.util.AdBlocker
import org.nivut.app.util.PrefsHelper
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * OPT-IN, AUTO-UPDATABLE HaGeZi BLOCK LISTS (feature #3).
 *
 * Nivut is offline-first. This is the ONLY subsystem besides the version check that
 * reaches the network, and only when the administrator turns the master switch on.
 *
 * HOW IT WORKS
 *  - A master switch ([MASTER_KEY]) plus one independent switch per [Category].
 *  - When on, a WorkManager periodic job (network-only, ~weekly) downloads the enabled
 *    categories from HaGeZi's wildcard onlydomains files, each validated before
 *    use, caches each one under `filesDir/hagezi/<id>.txt`, and then builds a UNION with
 *    the bundled base list and replaces `filesDir/adblock_list.txt` ATOMICALLY (renameTo).
 *  - [AdBlocker] already prefers `adblock_list.txt` over the bundled asset and does suffix
 *    matching, so a domain-only HaGeZi list works as a wildcard list. After each replace we
 *    call [AdBlocker.reload] to hot-swap with no protection gap.
 *
 * SAFETY INVARIANTS
 *  - PROTECTION NEVER DROPS ON FAILURE. A download that is empty, truncated, oversized or
 *    unparseable is rejected and the previous cache (and union) is kept untouched.
 *  - The union ALWAYS includes the bundled base list, so turning categories on never
 *    removes the existing ad/tracker coverage.
 *  - Turning a category OFF (or the master off) rebuilds the union LOCALLY and immediately,
 *    with no network needed, so removing content always works even offline.
 *  - Nothing arbitrary is executed or parsed: only exact HaGeZi raw URLs, only domain lines.
 */
object HageziListManager {

    /**
     * Master opt-in switch. Mirrored as a literal in [AdBlocker] (KEY_HAGEZI_MASTER) so the
     * DNS engine stays active for categories even when generic ad blocking is off.
     */
    const val MASTER_KEY = "hagezi_auto_update_enabled"

    private const val TAG = "HageziListManager"
    private const val WORK_NAME = "NivutHageziListUpdate"

    private const val KEY_LAST_UPDATE_AT = "hagezi_last_update_at"
    private const val KEY_LAST_RESULT = "hagezi_last_result"

    /** The file AdBlocker reads (its LOCAL_FILENAME). The union is renamed onto this path. */
    private const val ACTIVE_LIST_FILENAME = "adblock_list.txt"
    /** Bundled base list, always merged into the union. */
    private const val BASE_ASSET = "hagezi-light.txt"
    /** Per-category cache directory under filesDir. */
    private const val CACHE_DIR = "hagezi"

    private const val BASE_RAW =
        "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/"
    private const val TIMEOUT_MS = 20_000
    /** Hard cap per downloaded category (a HaGeZi onlydomains file is a few MiB). */
    private const val MAX_BYTES_PER_LIST = 24L * 1024 * 1024
    /** A valid download must yield at least this many domains, else it is rejected. */
    internal const val MIN_DOMAINS_PER_LIST = 50
    private const val PERIOD_DAYS = 7L

    /**
     * The downloadable categories. Each owns its own switch pref and cache file.
     * `fileName` is the HaGeZi wildcard onlydomains leaf name.
     */
    enum class Category(val id: String, val fileName: String, val prefKey: String) {
        NSFW("nsfw", "nsfw-onlydomains.txt", "hagezi_cat_nsfw"),
        GAMBLING("gambling", "gambling-onlydomains.txt", "hagezi_cat_gambling"),
        VPN_PROXY_BYPASS("doh-vpn-proxy-bypass", "doh-vpn-proxy-bypass-onlydomains.txt", "hagezi_cat_vpn_bypass"),
        FAKE("fake", "fake-onlydomains.txt", "hagezi_cat_fake"),
        PRO_MINI("pro.mini", "pro.mini-onlydomains.txt", "hagezi_cat_pro_mini");

        val url: String get() = BASE_RAW + fileName
        val cacheName: String get() = "$id.txt"
    }

    // ─────────────────────────────────────────────────────────────────────────
    // STATE
    // ─────────────────────────────────────────────────────────────────────────

    fun isMasterEnabled(context: Context): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(MASTER_KEY, false)

    fun isCategoryEnabled(context: Context, category: Category): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(category.prefKey, false)

    fun lastUpdateAt(context: Context): Long =
        PrefsHelper.getMdmPrefs(context).getLong(KEY_LAST_UPDATE_AT, 0L)

    fun lastResult(context: Context): String? =
        PrefsHelper.getMdmPrefs(context).getString(KEY_LAST_RESULT, null)

    /** Categories that actually feed the union right now: none unless the master is on. */
    private fun effectiveCategories(context: Context): List<Category> {
        if (!isMasterEnabled(context)) return emptyList()
        return Category.values().filter { isCategoryEnabled(context, it) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SWITCHES
    // ─────────────────────────────────────────────────────────────────────────

    fun setMasterEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        PrefsHelper.getMdmPrefs(app).edit().putBoolean(MASTER_KEY, enabled).apply()
        if (enabled) {
            schedule(app)
            // Rebuild now from whatever caches exist (instant), then refresh over the network.
            rebuildUnionAsync(app)
            requestUpdateNow(app)
        } else {
            cancel(app)
            // Revert the active list to the base only (explicit user action, offline-ok).
            rebuildUnionAsync(app)
        }
    }

    fun setCategoryEnabled(context: Context, category: Category, enabled: Boolean) {
        val app = context.applicationContext
        PrefsHelper.getMdmPrefs(app).edit().putBoolean(category.prefKey, enabled).apply()
        if (!isMasterEnabled(app)) return
        if (enabled) {
            // Show whatever is cached immediately, then fetch its fresh data.
            rebuildUnionAsync(app)
            requestUpdateNow(app)
        } else {
            // Remove it now (local, no network), then drop its cache.
            rebuildUnionAsync(app) {
                try {
                    File(cacheDir(app), category.cacheName).delete()
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SCHEDULING
    // ─────────────────────────────────────────────────────────────────────────

    /** Schedules the periodic update if the master is on; cancels it otherwise. Never throws. */
    fun scheduleIfEnabled(context: Context) {
        try {
            val app = context.applicationContext
            if (isMasterEnabled(app)) schedule(app) else cancel(app)
        } catch (t: Throwable) {
            Log.w(TAG, "scheduleIfEnabled failed: ${t.message}")
        }
    }

    private fun schedule(context: Context) {
        try {
            val request = PeriodicWorkRequestBuilder<UpdateWorker>(PERIOD_DAYS, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Could not schedule HaGeZi update: ${t.message}")
        }
    }

    private fun cancel(context: Context) {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not cancel HaGeZi update: ${t.message}")
        }
    }

    /** One-shot network fetch (used when a switch is toggled on). Never throws. */
    private fun requestUpdateNow(context: Context) {
        try {
            val request = OneTimeWorkRequestBuilder<UpdateWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME + "_now",
                ExistingWorkPolicy.REPLACE,
                request
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Could not request immediate HaGeZi update: ${t.message}")
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // DOWNLOAD + VALIDATE + UNION  (runs on background threads only)
    // ─────────────────────────────────────────────────────────────────────────

    private fun cacheDir(context: Context): File =
        File(context.filesDir, CACHE_DIR).apply { if (!exists()) mkdirs() }

    /**
     * SAFE-FALLBACK VALIDATION of a downloaded category body (pure, testable). Parses every line
     * with [AdBlocker.parseHostLine] and returns the clean domains, or `null` when the result is
     * too small to trust — an empty, truncated or garbage download — in which case the caller MUST
     * keep the previous cache so protection never drops. [downloadCategory] applies the exact same
     * rule ([MIN_DOMAINS_PER_LIST]) inline while streaming to disk.
     */
    internal fun validateDownloadedLines(lines: Sequence<String>): List<String>? {
        val domains = lines.mapNotNull { AdBlocker.parseHostLine(it) }.toList()
        return if (domains.size < MIN_DOMAINS_PER_LIST) null else domains
    }

    /**
     * The whole update: refresh the cache of each enabled category over the network
     * (keeping the old cache on failure), prune disabled caches, then rebuild the union.
     * Called only from [UpdateWorker] (a WorkManager background thread).
     */
    internal fun runUpdate(context: Context) {
        val app = context.applicationContext
        if (!isMasterEnabled(app)) return
        val dir = cacheDir(app)
        var ok = 0
        var failed = 0

        for (category in Category.values()) {
            if (isCategoryEnabled(app, category)) {
                if (downloadCategory(app, category, dir)) ok++ else failed++
            } else {
                // Not wanted: drop any stale cache to save space.
                try {
                    File(dir, category.cacheName).delete()
                } catch (_: Throwable) {
                }
            }
        }

        rebuildUnion(app)

        PrefsHelper.getMdmPrefs(app).edit()
            .putLong(KEY_LAST_UPDATE_AT, System.currentTimeMillis())
            .putString(KEY_LAST_RESULT, "ok=$ok failed=$failed")
            .apply()
        Log.i(TAG, "HaGeZi update done: ok=$ok failed=$failed")
    }

    /**
     * Downloads ONE category, validates it, and atomically replaces its cache file.
     * Returns true on success. On ANY failure the previous cache is left untouched.
     */
    private fun downloadCategory(context: Context, category: Category, dir: File): Boolean {
        var conn: HttpURLConnection? = null
        val tmp = File(dir, category.cacheName + ".tmp")
        return try {
            conn = (URL(category.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Accept", "text/plain")
                setRequestProperty("User-Agent", "Nivut-Android")
            }
            // HTTPS only: never fetch a block list over plaintext.
            if (conn !is HttpsURLConnection) return false
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                Log.i(TAG, "${category.id}: HTTP ${conn.responseCode}")
                return false
            }

            // Parse + validate straight from the stream, writing clean domains to tmp.
            var count = 0
            var totalBytes = 0L
            tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                reader.use { r ->
                    while (true) {
                        val raw = r.readLine() ?: break
                        totalBytes += raw.length + 1
                        if (totalBytes > MAX_BYTES_PER_LIST) {
                            Log.w(TAG, "${category.id}: exceeds size cap, rejected")
                            return false
                        }
                        val domain = AdBlocker.parseHostLine(raw) ?: continue
                        writer.write(domain)
                        writer.write("\n")
                        count++
                    }
                }
            }

            if (count < MIN_DOMAINS_PER_LIST) {
                Log.w(TAG, "${category.id}: only $count domains, rejected (kept previous)")
                tmp.delete()
                return false
            }

            val target = File(dir, category.cacheName)
            // Atomic within filesDir. Fall back to delete+rename if needed.
            if (target.exists() && !target.delete()) {
                Log.w(TAG, "${category.id}: could not replace old cache")
                tmp.delete()
                return false
            }
            if (!tmp.renameTo(target)) {
                Log.w(TAG, "${category.id}: rename failed")
                tmp.delete()
                return false
            }
            Log.i(TAG, "${category.id}: updated ($count domains)")
            true
        } catch (t: Throwable) {
            Log.i(TAG, "${category.id}: download failed: ${t.message}")
            try {
                tmp.delete()
            } catch (_: Throwable) {
            }
            false
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Rebuilds the active list as the UNION of the bundled base list plus every effective
     * category's cache, and swaps it in atomically, then reloads [AdBlocker]. If the master
     * is off (or no category is on), the active list becomes the base only. On any failure
     * the previous active list is kept. Runs synchronously; call from a background thread.
     */
    private fun rebuildUnion(context: Context) {
        val app = context.applicationContext
        val active = File(app.filesDir, ACTIVE_LIST_FILENAME)
        val tmp = File(app.filesDir, "$ACTIVE_LIST_FILENAME.tmp")
        try {
            val union = HashSet<String>(120_000)

            // 1. Base list (bundled asset) — always present.
            try {
                BufferedReader(InputStreamReader(app.assets.open(BASE_ASSET), Charsets.UTF_8)).use { r ->
                    while (true) {
                        val raw = r.readLine() ?: break
                        AdBlocker.parseHostLine(raw)?.let { union.add(it) }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Could not read base asset: ${t.message}")
            }

            // 2. Each effective category's cache (already clean domains, one per line).
            val dir = cacheDir(app)
            for (category in effectiveCategories(app)) {
                val f = File(dir, category.cacheName)
                if (!f.exists()) continue
                try {
                    f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            val d = line.trim()
                            if (d.isNotEmpty()) union.add(d)
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not read cache ${category.id}: ${t.message}")
                }
            }

            if (union.isEmpty()) {
                // Defensive: never publish an empty list. Leave the current one in place.
                Log.w(TAG, "Union empty, keeping current list")
                tmp.delete()
                return
            }

            tmp.bufferedWriter(Charsets.UTF_8).use { w ->
                for (d in union) {
                    w.write(d)
                    w.write("\n")
                }
            }

            if (active.exists() && !active.delete()) {
                Log.w(TAG, "Could not replace active list")
                tmp.delete()
                return
            }
            if (!tmp.renameTo(active)) {
                Log.w(TAG, "Active list rename failed")
                tmp.delete()
                return
            }
            Log.i(TAG, "Active block list rebuilt: ${union.size} domains")
        } catch (t: Throwable) {
            Log.w(TAG, "rebuildUnion failed: ${t.message}")
            try {
                tmp.delete()
            } catch (_: Throwable) {
            }
            return
        }

        // Hot-swap the in-memory set (no protection gap).
        AdBlocker.reload(app)
    }

    /** Runs [rebuildUnion] on a background thread; [after] (optional) runs first. */
    private fun rebuildUnionAsync(context: Context, after: (() -> Unit)? = null) {
        val app = context.applicationContext
        Thread({
            try {
                after?.invoke()
                rebuildUnion(app)
            } catch (t: Throwable) {
                Log.w(TAG, "rebuildUnionAsync failed: ${t.message}")
            }
        }, "NivutHageziRebuild").start()
    }

    /** WorkManager entry point. Always succeeds (retries next period). */
    class UpdateWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
        override fun doWork(): Result {
            try {
                runUpdate(applicationContext)
            } catch (t: Throwable) {
                Log.w(TAG, "HaGeZi update worker failed: ${t.message}")
            }
            return Result.success()
        }
    }
}

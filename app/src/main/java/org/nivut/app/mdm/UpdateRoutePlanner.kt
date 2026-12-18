package org.nivut.app.mdm

/**
 * PURE decisions of the "update an app" flow.
 *
 * No `Context`, no Android, no preferences: everything that decides WHICH ROUTE an app is
 * updated through, whether the store copy is usable on THIS device, and which explanation
 * is logged lives here so it can be tested on the JVM (`UpdateRoutePlannerTest`). The
 * Android side gathers the data; this side decides.
 *
 * Why there are two routes: Android has no API for an MDM app to tell Google Play "update
 * app X now". Updating "from Play Store" therefore means driving the Play Store screen
 * through Accessibility, which depends on language, Play Store version, device speed and
 * screen size. It can be made very robust, but not infallible. The only way that always
 * works is to download the APK and hand it to `PackageInstaller` as Device Owner.
 *
 *  - AUTO: apps installed by Google Play (or preinstalled) go through Google Play; the
 *    store copy is used only if Google Play cannot be used. Apps installed from elsewhere
 *    use the store copy silently when it is usable, otherwise Google Play.
 *  - GOOGLE PLAY: only Google Play.
 *  - STORE: only the store copy.
 *
 * The store copy is NEVER installed unless it is strictly newer than the installed app and
 * signed like it; the reason is reported BEFORE trying, instead of a mute "install failed".
 */
object UpdateRoutePlanner {

    // -- Route preference (`route` field of the UPDATE_APP command) --
    const val PREF_AUTO = "auto"
    const val PREF_PLAY = "play"
    const val PREF_HOSTED = "hosted"

    // -- Effective route --
    const val ROUTE_PLAY_STORE = "PLAY_STORE"
    const val ROUTE_HOSTED = "HOSTED"
    /** Not decided yet (the store is being queried). */
    const val ROUTE_UNDECIDED = ""

    // -- Results. They are the same strings as UpdateFlowManager.RESULT_*. --
    const val RESULT_UPDATED = "UPDATED"
    const val RESULT_UP_TO_DATE = "UP_TO_DATE"
    const val RESULT_CANCELLED = "CANCELLED"
    const val RESULT_TIMEOUT = "TIMEOUT"
    const val RESULT_ERROR = "ERROR"
    const val RESULT_NO_SPACE = "NO_SPACE"
    const val RESULT_NEEDS_ACCOUNT = "NEEDS_ACCOUNT"
    const val RESULT_NOT_AVAILABLE = "NOT_AVAILABLE"
    const val RESULT_STORE_ERROR = "STORE_ERROR"

    // -- Stages. UpdateFlowManager.STAGE_* take them from here. --
    const val STAGE_IDLE = "IDLE"
    const val STAGE_PREPARING = "PREPARING"
    /** Querying the Nivut store to choose the route. */
    const val STAGE_CHOOSING_ROUTE = "CHOOSING_ROUTE"
    const val STAGE_OPENING_STORE = "OPENING_STORE"
    const val STAGE_WAITING_STORE = "WAITING_STORE"
    /**
     * The phone is LOCKED. The black overlay is an accessibility window that sits above the
     * keyguard, so covering the lock screen would stop the user from unlocking; Google Play,
     * opened behind the keyguard, would never be seen.
     */
    const val STAGE_WAITING_UNLOCK = "WAITING_UNLOCK"
    const val STAGE_LOOKING_BUTTON = "LOOKING_BUTTON"
    const val STAGE_CONFIRMING = "CONFIRMING"
    /** Google Play has the download queued / preparing, with no install session yet. */
    const val STAGE_QUEUED = "QUEUED"
    const val STAGE_DOWNLOADING = "DOWNLOADING"
    const val STAGE_INSTALLING = "INSTALLING"
    const val STAGE_HOSTED_DOWNLOADING = "HOSTED_DOWNLOADING"
    const val STAGE_HOSTED_VERIFYING = "HOSTED_VERIFYING"
    const val STAGE_HOSTED_INSTALLING = "HOSTED_INSTALLING"
    const val STAGE_FINISHING = "FINISHING"

    fun normalizePref(raw: String?): String = when (raw?.trim()?.lowercase()) {
        PREF_PLAY, "playstore", "play_store", "google_play" -> PREF_PLAY
        PREF_HOSTED, "tienda", "store" -> PREF_HOSTED
        else -> PREF_AUTO
    }

    /** An entry of an APK catalog (there is none today: Nivut does not download APKs). */
    data class StoreEntry(
        val packageName: String,
        val apkUrl: String,
        val sha256: String?,
        val label: String?
    )

    private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")

    /**
     * Why this store entry can NOT be used to update `targetPkg`.
     * `null` = it can (the APK itself is judged later by [judgeHostedApk]).
     */
    fun hostedProblem(entry: StoreEntry?, targetPkg: String): String? = when {
        entry == null -> "the app is not loaded in the Nivut store"
        entry.packageName != targetPkg -> "the store entry belongs to another package (${entry.packageName})"
        !entry.apkUrl.trim().startsWith("https://") -> "the store entry has no https link to the APK"
        entry.sha256.isNullOrBlank() || !SHA256_RE.matches(entry.sha256.trim()) ->
            "the store entry has no sha256 fingerprint (nothing is installed without one)"
        else -> null
    }

    /**
     * `why` is the REASON, without the route name (the caller adds it: "Chosen route:
     * Google Play. <why>"). Starts with a capital letter and ends with a period.
     */
    sealed class Plan {
        /** Download the store copy and install it silently. */
        data class Hosted(val entry: StoreEntry, val why: String) : Plan()
        /** Open Google Play and drive it with Accessibility. */
        data class PlayStore(val why: String) : Plan()
        /** There is no way to update: the flow closes with this result and reason. */
        data class Fail(val result: String, val message: String) : Plan()
    }

    /**
     * The initial route.
     *
     * @param installedVc versionCode installed now.
     * @param cachedHostedVc versionCode of the store copy IF an APK with that same fingerprint
     *   was already inspected (local cache); avoids downloading a large APK just to learn
     *   again that it is old. `null` = not known yet.
     * @param accessibilityOn whether Nivut's Accessibility service is running.
     * @param playStoreProblem `null` if Google Play can be used; otherwise why not.
     * @param playManaged whether Google Play installed the app (or it is preinstalled); decides
     *   which route goes first in AUTO mode.
     */
    fun plan(
        pref: String,
        targetPkg: String,
        entry: StoreEntry?,
        installedVc: Long,
        cachedHostedVc: Long?,
        accessibilityOn: Boolean,
        playStoreProblem: String?,
        playManaged: Boolean = true
    ): Plan {
        val p = normalizePref(pref)
        val problem = hostedProblem(entry, targetPkg)
        val playWhyNot: String? = when {
            playStoreProblem != null -> playStoreProblem
            !accessibilityOn -> "Nivut's Accessibility service is not active, and without it " +
                "opening Google Play would leave the store open without protection"
            else -> null
        }

        when (p) {
            PREF_HOSTED -> {
                return if (problem == null) {
                    Plan.Hosted(entry!!, "Chosen by the administrator.")
                } else {
                    Plan.Fail(RESULT_NOT_AVAILABLE, "An update from the Nivut store was requested, but $problem.")
                }
            }
            PREF_PLAY -> {
                return if (playWhyNot == null) {
                    Plan.PlayStore("Chosen by the administrator.")
                } else {
                    Plan.Fail(RESULT_ERROR, "Cannot update through Google Play: $playWhyNot.")
                }
            }
        }

        // -- AUTO --
        if (problem == null) {
            val vcTienda = cachedHostedVc
            val copiaSirve = vcTienda == null || vcTienda > installedVc
            if (copiaSirve && (!playManaged || playWhyNot != null)) {
                val detalle = if (vcTienda != null) " (version $vcTienda against $installedVc installed)" else ""
                val porQue = if (!playManaged) {
                    "Google Play did not install this app, and Google Play can only replace an app signed like its own"
                } else {
                    "Google Play cannot be used on this device ($playWhyNot)"
                }
                return Plan.Hosted(entry!!, "$porQue$detalle.")
            }
            if (playWhyNot == null) {
                return Plan.PlayStore(
                    if (!copiaSirve) {
                        // The store copy was already inspected and is not newer: do not download it again.
                        "The store copy (version $vcTienda) is not newer than the installed one ($installedVc)."
                    } else {
                        "Google Play installed it and always has the latest version. (The app is also in the " +
                            "Nivut store: if Google Play fails, you can retry by choosing the store.)"
                    }
                )
            }
            val porQue = "the store copy (version $vcTienda) is not newer than the installed one ($installedVc)"
            return Plan.Fail(RESULT_ERROR, "There is no way to update: $porQue, and also $playWhyNot.")
        }
        return if (playWhyNot == null) {
            Plan.PlayStore(
                if (entry == null) "The app is not in the Nivut store."
                else "The Nivut store cannot be used: ${problem}."
            )
        } else {
            Plan.Fail(
                RESULT_ERROR,
                "There is no safe way to update this app: $playWhyNot; and not through the store either: $problem."
            )
        }
    }

    // ---------------------------------------------------------------------------
    // Is the ALREADY DOWNLOADED store copy usable on this device?
    // ---------------------------------------------------------------------------

    /** Result of comparing the downloaded APK's signature with the installed app's. */
    enum class Firma { COINCIDE, DISTINTA, DESCONOCIDA, NO_INSTALADA }

    sealed class HostedVerdict {
        object Install : HostedVerdict()
        /**
         * Not installed. `fallbackToPlay` = it makes sense to try Google Play (almost always:
         * the problem is with THAT copy, not with the app).
         */
        data class Reject(val reason: String, val fallbackToPlay: Boolean) : HostedVerdict()
    }

    /**
     * Verdict on the store APK, with the file already downloaded and its sha256 verified
     * (`ApkChecksum` does that first). Questions go from cheapest and most conclusive to least.
     *
     * @param archivePkg package declared by the APK (`null` = the file could not be read).
     * @param apkAbis `lib/<abi>/` folders of the APK (empty = no native code).
     * @param deviceAbis `Build.SUPPORTED_ABIS` of the device.
     */
    fun judgeHostedApk(
        targetPkg: String,
        archivePkg: String?,
        archiveVc: Long,
        installedVc: Long,
        archiveMinSdk: Int,
        deviceSdk: Int,
        apkAbis: Set<String>,
        deviceAbis: List<String>,
        firma: Firma
    ): HostedVerdict {
        if (archivePkg.isNullOrBlank()) {
            return HostedVerdict.Reject("the store APK could not be read (damaged or incomplete file)", true)
        }
        if (archivePkg != targetPkg) {
            return HostedVerdict.Reject("the store APK belongs to another app ($archivePkg), not $targetPkg", true)
        }
        if (archiveVc <= installedVc) {
            val cual = if (archiveVc == installedVc) "is the same version as the installed one ($installedVc)"
            else "is older (version $archiveVc) than the installed one ($installedVc)"
            return HostedVerdict.Reject("the store copy $cual", true)
        }
        if (archiveMinSdk > deviceSdk) {
            return HostedVerdict.Reject(
                "the store copy needs Android API $archiveMinSdk and this device has API $deviceSdk", true
            )
        }
        if (!abiCompatible(apkAbis, deviceAbis)) {
            return HostedVerdict.Reject(
                "the store copy only ships code for ${apkAbis.sorted().joinToString(", ")} and this " +
                    "device is ${deviceAbis.joinToString(", ").ifBlank { "unknown" }}", true
            )
        }
        return when (firma) {
            Firma.COINCIDE -> HostedVerdict.Install
            Firma.DISTINTA -> HostedVerdict.Reject(
                "the store copy is signed by a different developer than the installed app: Android does not " +
                    "allow replacing one with the other", true
            )
            // One of the two signatures could not be read (some Android versions do not return the
            // archive's). That is no reason not to try: the sha256 already guarantees the file is the
            // published one, and Android itself NEVER replaces an app with one signed differently. If
            // they differ, the install fails with its own reason and, in AUTO mode, Google Play is used.
            Firma.DESCONOCIDA -> HostedVerdict.Install
            Firma.NO_INSTALADA -> HostedVerdict.Reject("the app is no longer installed on the device", false)
        }
    }

    /**
     * Does the APK's native code run on this device? An APK without `lib/` runs anywhere.
     * Some store APKs ship only `arm64-v8a` or only `armeabi-v7a`; on the wrong device Android
     * rejects them with INSTALL_FAILED_NO_MATCHING_ABIS.
     */
    fun abiCompatible(apkAbis: Set<String>, deviceAbis: List<String>): Boolean {
        if (apkAbis.isEmpty()) return true
        if (deviceAbis.isEmpty()) return true   // unknown: let Android decide
        return apkAbis.any { it in deviceAbis }
    }

    /** The ABIs of an APK from its zip entry names (`lib/<abi>/x.so`). */
    fun abisFromZipEntries(names: Iterable<String>): Set<String> {
        val out = LinkedHashSet<String>()
        for (n in names) {
            if (!n.startsWith("lib/")) continue
            val resto = n.substring(4)
            val barra = resto.indexOf('/')
            if (barra <= 0) continue
            // Only counts if there is a real library inside.
            if (!resto.endsWith(".so")) continue
            out.add(resto.substring(0, barra))
        }
        return out
    }

    // ---------------------------------------------------------------------------
    // Silent install failures (PackageInstaller.EXTRA_STATUS)
    // ---------------------------------------------------------------------------

    // PackageInstaller.STATUS_* values, copied here to avoid importing Android.
    const val STATUS_PENDING_USER_ACTION = -1
    const val STATUS_SUCCESS = 0
    const val STATUS_FAILURE = 1
    const val STATUS_FAILURE_BLOCKED = 2
    const val STATUS_FAILURE_ABORTED = 3
    const val STATUS_FAILURE_INVALID = 4
    const val STATUS_FAILURE_CONFLICT = 5
    const val STATUS_FAILURE_STORAGE = 6
    const val STATUS_FAILURE_INCOMPATIBLE = 7

    data class InstallFailure(val result: String, val reason: String, val fallbackToPlay: Boolean)

    /**
     * What to do when the system rejected the store copy's installation. Without space there
     * is no point in going to Google Play (it would lack the same); otherwise the problem is
     * that copy and Google Play may still work.
     */
    fun hostedInstallFailure(status: Int, message: String?): InstallFailure {
        val msg = message?.trim().orEmpty()
        val sinEspacio = status == STATUS_FAILURE_STORAGE || msg.contains("INSUFFICIENT_STORAGE", ignoreCase = true)
        if (sinEspacio) {
            return InstallFailure(RESULT_NO_SPACE, "the system has no space to install the store copy" +
                (if (msg.isNotEmpty()) " ($msg)" else ""), false)
        }
        val porQue = when (status) {
            STATUS_FAILURE_INCOMPATIBLE -> "the store copy is not compatible with this device"
            STATUS_FAILURE_CONFLICT -> "the store copy conflicts with the installed app (signature or another version)"
            STATUS_FAILURE_INVALID -> "the system says the store copy is not a valid APK"
            STATUS_FAILURE_BLOCKED -> "a device policy blocked the installation"
            STATUS_FAILURE_ABORTED -> "the installation was aborted"
            STATUS_PENDING_USER_ACTION -> "the system asked for manual confirmation (should not happen for a Device Owner)"
            else -> "the system rejected the installation"
        }
        return InstallFailure(RESULT_ERROR, porQue + (if (msg.isNotEmpty()) " ($msg)" else ""), true)
    }

    /** Is a download/install error a lack of space? (Going to Google Play will not fix it.) */
    fun isNoSpaceMessage(msg: String?): Boolean {
        if (msg.isNullOrBlank()) return false
        val m = msg.lowercase()
        return m.contains("enospc") || m.contains("no space left") || m.contains("insufficient_storage") ||
            m.contains("insufficient storage")
    }

    // ---------------------------------------------------------------------------
    // Cache of "which version the store copy with a given fingerprint carries".
    //
    // Avoids downloading a large APK every time an app whose store copy is known to be old
    // is updated. Indexed by the first 16 characters of the fingerprint: replacing the APK
    // changes the fingerprint, so the old entry stops applying. Format `sha16=versionCode;...`.
    // ---------------------------------------------------------------------------

    const val VC_CACHE_MAX = 30

    private fun vcKey(sha: String) = sha.trim().lowercase().take(16)

    fun vcCacheGet(raw: String?, sha: String?): Long? {
        if (raw.isNullOrBlank() || sha.isNullOrBlank()) return null
        val k = vcKey(sha)
        for (part in raw.split(';')) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            if (part.substring(0, i) == k) return part.substring(i + 1).toLongOrNull()
        }
        return null
    }

    fun vcCachePut(raw: String?, sha: String, vc: Long, max: Int = VC_CACHE_MAX): String {
        val k = vcKey(sha)
        val items = (raw ?: "").split(';').filter { it.isNotBlank() && !it.startsWith("$k=") }.toMutableList()
        if (vc >= 0L) items.add("$k=$vc")
        while (items.size > max) items.removeAt(0)
        return items.joinToString(";")
    }

    /**
     * The reason for a TIMEOUT close, by the stage the flow was in. Says where it got stuck
     * instead of a generic "the update took too long".
     */
    fun timeoutReasonForStage(stage: String?): String = when (stage) {
        STAGE_WAITING_UNLOCK -> "The phone stayed locked and nobody unlocked it in time for Google Play to open."
        STAGE_CHOOSING_ROUTE -> "The Nivut store could not be queried in time (no network?)."
        STAGE_PREPARING, STAGE_OPENING_STORE, STAGE_WAITING_STORE -> "Google Play never showed the app page."
        STAGE_LOOKING_BUTTON, STAGE_CONFIRMING -> "The update button could not be found or pressed in time."
        STAGE_QUEUED -> "Google Play left the download waiting and it never started (another download running, no Wi-Fi, or paused)."
        STAGE_DOWNLOADING -> "The download from Google Play did not finish in time."
        STAGE_INSTALLING -> "The installation did not finish in time."
        STAGE_HOSTED_DOWNLOADING -> "The download from the Nivut store did not finish in time."
        STAGE_HOSTED_VERIFYING -> "The verification of the store copy did not finish in time."
        STAGE_HOSTED_INSTALLING -> "The system did not confirm the installation of the store copy."
        else -> "The update took too long and was cancelled."
    }

    // ---------------------------------------------------------------------------
    // A flow left ORPHANED because the Nivut process restarted
    // ---------------------------------------------------------------------------

    /**
     * Must the flow left open be closed when the process starts? `null` = no.
     *
     * Choosing the route, downloading the store copy and verifying it run in a coroutine of
     * THIS process; if the process dies midway nobody finishes the work. NOT touched:
     *  - the Google Play route: Accessibility resumes it when it reconnects;
     *  - a silent install already handed to the system (HOSTED_INSTALLING): Android finishes it
     *    even if Nivut restarts.
     *
     * @param route the saved route; absent is read as Google Play.
     * @return the reason, ready for the step log.
     */
    fun orphanReasonAfterRestart(route: String?, stage: String?): String? {
        if (route == ROUTE_PLAY_STORE) return null
        if (stage == STAGE_HOSTED_INSTALLING) return null
        val donde = when {
            route != ROUTE_HOSTED -> "while choosing how to update (querying the Nivut store)"
            stage == STAGE_HOSTED_DOWNLOADING -> "while downloading the store copy"
            stage == STAGE_HOSTED_VERIFYING -> "while verifying the store copy"
            else -> "in the middle of the update from the store"
        }
        return "Nivut restarted $donde, and that work was lost with the restart"
    }

    // ---------------------------------------------------------------------------
    // Is the Google Play download moving even if its bar does not say how much?
    // ---------------------------------------------------------------------------

    /**
     * Fingerprint of the NUMBERS on the Google Play screen.
     *
     * While downloading, Play Store shows "45 %" or "12 MB of 30 MB" and that changes; the fixed
     * parts of the listing (rating, "10 M+", "3+") do not. If the fingerprint changes the
     * download moved. Needed for Play Store versions that draw an indeterminate bar but advance
     * the text; without it a working download was treated as "queued" and cut. If something
     * else changes on screen the effect is to wait longer, which is the safe side.
     *
     * @param texts the short texts on screen, in tree order.
     */
    fun progressSignature(texts: List<String>): String {
        val sb = StringBuilder()
        for (t in texts) {
            if (t.length > 40 || t.none { it.isDigit() }) continue
            if (sb.isNotEmpty()) sb.append('|')
            sb.append(t)
            if (sb.length > 400) break
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------------------
    // Google Play does not show up
    // ---------------------------------------------------------------------------

    /**
     * How long to wait before reopening Google Play, by how many CONSECUTIVE times it was
     * opened without ever being seen.
     *
     * When something kills Play Store right after it starts, reopening every 1.5 s is a crash
     * loop that fixes nothing and hides the cause. The first retry stays fast (the normal case:
     * the user pressed Home); later ones wait longer each time.
     */
    fun storeRelaunchGapMs(seguidasSinVerla: Int): Long = when {
        seguidasSinVerla <= 0 -> 1_500L
        seguidasSinVerla == 1 -> 3_000L
        seguidasSinVerla == 2 -> 5_000L
        seguidasSinVerla == 3 -> 8_000L
        else -> 12_000L
    }

    /** How many times something may block Google Play again before closing with a message. */
    const val MAX_STORE_REBLOCKS = 3

    /**
     * What keeps Google Play off screen, in words, from what can be MEASURED (not what is
     * seen). `null` = nothing measurable: Play Store is enabled and the cause is something else.
     *
     * @param hidden `DevicePolicyManager.isApplicationHidden`: hidden = "not installed" for
     *   Android; opening it closes it ("is package not installed?").
     * @param suspended `isPackageSuspended`: a "app paused" dialog replaces the listing.
     * @param lockTaskBlocks kiosk mode (Lock Task) is active and Play Store is not on its
     *   list, so Android will not bring it to the front.
     */
    fun playStoreBlockReason(hidden: Boolean, suspended: Boolean, lockTaskBlocks: Boolean): String? {
        val partes = ArrayList<String>(3)
        if (hidden) partes.add("it is hidden")
        if (suspended) partes.add("it is suspended")
        if (lockTaskBlocks) partes.add("kiosk mode does not let it open")
        return if (partes.isEmpty()) null else partes.joinToString(" and ")
    }
}

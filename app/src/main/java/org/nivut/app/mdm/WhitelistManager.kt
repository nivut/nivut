package org.nivut.app.mdm

import android.content.Context
import org.nivut.app.dns.DomainRuleTrie
import org.nivut.app.dns.DomainSafety
import org.nivut.app.dns.RuleType
import org.nivut.app.dns.normalizeDomain
import org.nivut.app.util.PrefsHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/**
 * WHITELIST MODE.
 *
 * A strict filter with a whitelist: only specific apps are allowed, with all their kosher domains and
 * subdomains. Allowing an app also allows downloading its package from the store and its domains.
 * Forbidding an app hides and blocks it if it is on the device, blocks downloading it from the store,
 * and blocks its domains. All with a single tap.
 *
 * THE THREE DESIGN DECISIONS TO KNOW BEFORE TOUCHING THIS
 *
 * **1. The whitelist is GLOBAL by domain, not per app.** That is not a simplification: it is the only
 *    way that works. Android's DNS queries leave through `netd` on behalf of the app, so the socket UID
 *    is the system's and the filter CANNOT know which app asked, which is why the "per app" branch
 *    almost never runs. A "per app" whitelist would be dead code. What is done is the union: the
 *    domains of all allowed apps form ONE set, and what is not in that set resolves for nobody.
 *
 * **2. From that comes, for free, the answer to "unmarked apps have no internet".** There is no need to
 *    block them one by one or hide them: if their domains are not on the list, they do not resolve and
 *    the app is left offline by itself. **And the limit must be stated plainly: an app that talks
 *    directly to an IP, or uses DNS over HTTPS, evades this.** It is the known limitation of layer 2 as
 *    a whole, not specific to whitelist mode.
 *
 * **3. It starts in SIMULATION, and that is not timidity.** No domain list written in advance can be
 *    complete (see the comment of `WhitelistCatalog`). In simulation mode nothing is blocked: what
 *    WOULD have been blocked is noted and published. With that the owner completes the lists by looking
 *    at real device data instead of guessing, and only then switches to STRICT. Switching to strict
 *    without simulating is the fastest way to leave a phone half working with no idea why.
 *
 * ORDER OF PRECEDENCE (the same NivutVpnService.handleDnsQuery applies)
 *
 *   1. FORCE_BLOCK / FORCE_ALLOW of the DNS section  <- beat EVERYTHING, always.
 *   2. BLOCK of the whitelist                        <- even with the mode off.
 *   3. ALLOW of the whitelist / infrastructure       <- only with the mode on.
 *   4. With the mode on: what did not match is blocked.
 *   5. With the mode off: the usual chain continues (adblock, GIF, Google account...).
 *
 * Point 1 means a domain can be specifically allowed or forbidden from the DNS section with force
 * block/allow: those two rules are resolved BEFORE this and so remain the final word.
 *
 * Point 2 with the mode off is what makes "forbid an app" work by itself: its domains are closed even
 * if the strict filter is not active.
 */
class WhitelistManager(private val context: Context) {

    companion object {
        const val KEY_ENABLED = "whitelist_mode_enabled"
        const val KEY_SIMULATION = "whitelist_mode_simulation"
        const val KEY_ALLOW_SHARED_CDN = "whitelist_allow_shared_cdn"
        /** JSON: {"pkg": "allow"|"block"} - GLOBAL decision per app (the fleet catalog). */
        const val KEY_DECISIONS = "whitelist_decisions"

        /**
         * JSON: {"pkg": "allow"|"block"|"unset"} - THIS DEVICE'S OWN decision, which beats the global one.
         *
         * It lets one device's screen be real: without overrides, whatever the administrator touched on ONE
         * device would apply to the whole fleet, the costliest surprise an MDM can give.
         *
         * `unset` is stored EXPLICITLY and the key is not deleted: "on this device this app is unmarked" is a
         * different decision from "on this device I said nothing", because the first must be able to override
         * a global `allow`. Same care as `EnrollmentProfiles.POST_ALTA` with "key absent" versus "key false".
         */
        const val KEY_DEVICE_DECISIONS = "whitelist_device_decisions"
        /** JSON: {"pkg": {"label":..., "allow":[...], "block":[...], "apkUrl":...}} - apps added from the admin tool. */
        const val KEY_CUSTOM = "whitelist_custom_apps"
        /** Packages hidden/suspended specifically by the whitelist (to unhide them when removed without touching manual blocks). */
        const val KEY_WHITELIST_HIDDEN_PKGS = "whitelist_hidden_pkgs"
        /** Whitelist catalog of THIS device (`WhitelistCatalogIo.toJson`). If missing, `default_whitelist_catalog.txt` is used. */
        const val KEY_DEVICE_WHITELIST_JSON = "whitelist_device_catalog_json"
        const val KEY_DEVICE_WHITELIST_UPDATED_AT = "whitelist_device_catalog_updated_at"
        /** Packages for which whitelist mode turned on "No web" (to release only its own when turning off or editing). */
        const val KEY_WHITELIST_NOWEB_OWNED = "whitelist_noweb_owned_pkgs"
        private const val DEFAULT_CATALOG_ASSET = "default_whitelist_catalog.txt"

        @Volatile private var cachedDefaultCatalog: WhitelistCatalogIo.DeviceWhitelistCatalog? = null

        const val STATE_ALLOW = "allow"
        const val STATE_BLOCK = "block"
        const val STATE_UNSET = "unset"

        /**
         * Cap of distinct domains the audit publishes. 300 is plenty to complete the lists of 25 apps and
         * bounds the local record: without a cap, a device with a misconfigured whitelist would publish
         * thousands of domains per hour.
         */
        private const val AUDIT_MAX_DOMAINS = 300

        /**
         * The Trie is shared between the tunnel's reader thread and the UI. It is rebuilt whole and published
         * at once (AtomicReference), like DomainRuleEngine: the hot path never takes a lock.
         *
         * It is static on purpose. `handleDnsQuery` runs up to hundreds of times per minute and cannot build
         * a WhitelistManager (or read SharedPreferences) per query.
         */
        private val trieRef = AtomicReference(DomainRuleTrie.build(emptyMap()))
        private val loadedRef = AtomicReference(false)

        /** In-memory copy of the switches, so preferences are not read per query. */
        @Volatile private var cachedEnabled = false
        @Volatile private var cachedSimulation = true

        /** Audit: domain -> how many times it was blocked (or would have been). */
        private val auditLock = Any()
        private val auditCounts = LinkedHashMap<String, Int>()
        @Volatile private var auditDroppedDomains = 0

        /**
         * Is the mode on? Reads the in-memory mirror; if never loaded, falls back to preferences ONCE. With
         * `false` the caller does not even query the Trie to decide whether to block what is unlisted (but
         * does for explicit BLOCKs).
         */
        fun isEnabledCached(): Boolean = cachedEnabled

        fun isSimulationCached(): Boolean = cachedSimulation

        /**
         * Decision for a domain. THE hot-path function: one Trie lookup and nothing else. Returns:
         *   - `RuleType.FORCE_BLOCK` / `RuleType.BLOCK` -> block (domain of a forbidden app or fixed block)
         *   - `RuleType.ALLOW`       -> allowed by an allowed app
         *   - `RuleType.FORCE_ALLOW` -> infrastructure: allowed no matter what
         *   - `null`                 -> on no list
         */
        fun decide(domain: String): RuleType? = trieRef.get().resolve(domain)

        /** Records a domain blocked (or that would have been) by the whitelist. */
        fun recordAudit(domain: String) {
            synchronized(auditLock) {
                val current = auditCounts[domain]
                if (current != null) {
                    auditCounts[domain] = current + 1
                } else {
                    if (auditCounts.size >= AUDIT_MAX_DOMAINS) {
                        auditDroppedDomains++
                        return
                    }
                    auditCounts[domain] = 1
                }
            }
        }

        /** Copy sorted by hit count, to publish. */
        fun auditSnapshot(): List<Pair<String, Int>> = synchronized(auditLock) {
            auditCounts.entries.map { it.key to it.value }.sortedByDescending { it.second }
        }

        fun auditDropped(): Int = auditDroppedDomains

        fun clearAudit() {
            synchronized(auditLock) {
                auditCounts.clear()
                auditDroppedDomains = 0
            }
        }

        fun isLoaded(): Boolean = loadedRef.get()

        internal fun publish(trie: DomainRuleTrie, enabled: Boolean, simulation: Boolean) {
            trieRef.set(trie)
            cachedEnabled = enabled
            cachedSimulation = simulation
            loadedRef.set(true)
        }

        /**
         * Builds the domain -> rule map. **A pure function on purpose**: it touches no preferences, no system
         * and needs no Context, so it can be exercised entirely off the device. It is the part of whitelist
         * mode where a mistake costs dearly (a wrong order and `tenor.googleapis.com` ends up allowed, or
         * `mtalk.google.com` blocked and the device deaf to push), and exactly the part a type-check cannot verify.
         *
         * **THE INSERTION ORDER IS THE SPECIFICATION, NOT A DETAIL.** The Trie stores one rule per node: the
         * last write on the SAME domain wins, and between different domains the most specific wins. From
         * lowest to highest priority:
         *
         *   1. shared CDNs                  (ALLOW, only if the switch is on)
         *   2. domains of allowed apps      (ALLOW)
         *   3. domains of forbidden apps    (BLOCK)  <- closed entirely
         *   4. infrastructure               (FORCE_ALLOW)
         *   5. non-kosher inside apps       (BLOCK)  <- payment-app offers, Waze forum, Tenor...
         *   6. fixed blocks                 (BLOCK)  <- beat even infrastructure
         *
         * **5 is "blocks of ALL catalog apps, marked or not"** and runs after infrastructure. See
         * `alwaysBlockedInAppDomains`: a host being non-kosher content is a property of the host and not of
         * the decision about the app, so it cannot depend on the administrator having marked that app.
         *
         * 5 and 6 go after ALL permissions so which of two apps won over a shared domain does not depend on map
         * order, and go last because `tenor.googleapis.com` must beat `googleapis.com` from 4 even if someone
         * adds a custom app that allows it.
         */
        /**
         * Allowed domains of an app: those of the factory catalog **plus** those added from the admin tool.
         *
         * **They are ADDED, not replaced, a deliberate correction.** The first version did
         * `custom[pkg] ?: catalog`, so adding a single domain from the audit left the app with THAT domain and
         * removed the rest. Seeing a missing domain and adding it with one click is the main flow of whitelist
         * mode, so the replacing variant made the most used path the easiest way to break an app.
         *
         * To REMOVE a factory domain the list does not need to be replaceable: putting it on that app's
         * blocked list is enough, as they are written after all permissions and therefore win.
         */
        private fun allowedDomainsOf(pkg: String, custom: Map<String, CustomApp>): List<String> =
            (WhitelistCatalog.entryFor(pkg)?.allow ?: emptyList()) + (custom[pkg]?.allow ?: emptyList())

        /**
         * Non-kosher domains of an app: those of the factory catalog **minus the ones the admin explicitly
         * unblocked**, plus those the admin added.
         *
         * **`unblock` exists because the factory catalog was written from documentation, not by measuring the
         * app.** If one of those decisions is wrong (e.g. marking as "embedded help" a host a payment app needs
         * to pay), there used to be no way to fix it from the admin tool: blocks are written after all
         * permissions, so they always won and the only exit was a per-device `FORCE_ALLOW` in the DNS section.
         * Now the fix is global and lives where the list is seen.
         *
         * **It is not symmetric with `allow` on purpose.** To REMOVE a factory-allowed domain nothing new is
         * needed: putting it in `block`, written later, is enough. To remove a BLOCK nothing was enough,
         * because nothing is written later. Hence this field and only this one.
         */
        private fun blockedDomainsOf(pkg: String, custom: Map<String, CustomApp>): List<String> {
            val factory = WhitelistCatalog.entryFor(pkg)?.block ?: emptyList()
            val unblocked = (custom[pkg]?.unblock ?: emptyList()).map { normalizeDomain(it) }.toSet()
            return factory.filter { normalizeDomain(it) !in unblocked } + (custom[pkg]?.block ?: emptyList())
        }

        /**
         * THE NON-KOSHER DOMAINS OF AN APP ARE CLOSED EVEN IF THE APP IS ALLOWED, AND EVEN IF WHITELIST MODE
         * IS OFF.
         *
         * It was a measured hole. The catalog's `block` lists only entered the Trie for apps with an explicit
         * saved DECISION (`allow` or `block`). So on a normal device (blacklist mode, untouched catalog, empty
         * `decisions`) the **39 non-kosher domains living inside apps the device uses** all resolved:
         * `support/help/forum/blog.waze.com`, `translate.google.com` (which translates whole pages, i.e. a
         * browsing proxy), and Tenor/Giphy inside Messages. Only 8 domains were always closed, those of
         * `BLOCK_ALWAYS`.
         *
         * Allowing or forbidding an app is one thing; a host of that app being non-kosher content is **a
         * property of the host**, not of the decision. So it now applies over the WHOLE catalog and ALL custom
         * apps, without looking at state, and is written in the same final pass as `BLOCK_ALWAYS`.
         *
         * **It has NO switch, deliberately.** The admin tool had too many switches and adding one more for
         * something requested unconditionally would go backwards. "A switch that is off by default only
         * protects whoever remembers to turn it on." The emergency exit already exists and is better than a
         * switch because it is per domain and per device: a `FORCE_ALLOW` in the DNS section is resolved
         * BEFORE this and wins (point 1 of the precedence order). To correct the catalog for the whole fleet
         * there is `unblock`, above.
         */
        private fun alwaysBlockedInAppDomains(custom: Map<String, CustomApp>): List<String> {
            val out = mutableListOf<String>()
            for (entry in WhitelistCatalog.APPS) out.addAll(blockedDomainsOf(entry.packageName, custom))
            // Custom apps added from the admin tool that are NOT in the factory catalog: their blocks count too.
            // `blockedDomainsOf` already merges both sources, so for apps that are in the catalog this duplicates
            // nothing (and a duplicate would be harmless: same rule on the same Trie node).
            for (pkg in custom.keys) {
                if (WhitelistCatalog.entryFor(pkg) == null) out.addAll(blockedDomainsOf(pkg, custom))
            }
            return out
        }

        fun buildRules(
            decisions: Map<String, String>,
            custom: Map<String, CustomApp>,
            includeSharedCdn: Boolean
        ): Map<String, RuleType> {
            val rules = mutableMapOf<String, RuleType>()

            if (includeSharedCdn) {
                for (d in WhitelistCatalog.SHARED_CDN) rules[normalizeDomain(d)] = RuleType.ALLOW
            }

            for ((pkg, state) in decisions) {
                if (state != STATE_BLOCK) continue
                val todos = allowedDomainsOf(pkg, custom) + blockedDomainsOf(pkg, custom)
                // FORCE_BLOCK guarantees that infrastructure subdomains (e.g. translate.googleapis.com) are also
                // blocked when the app is forbidden, while an exact INFRASTRUCTURE domain is overwritten again in the
                // next pass.
                for (d in todos) rules[normalizeDomain(d)] = RuleType.FORCE_BLOCK
            }

            for ((pkg, state) in decisions) {
                if (state != STATE_ALLOW) continue
                for (d in allowedDomainsOf(pkg, custom)) rules[normalizeDomain(d)] = RuleType.ALLOW
            }

            for (d in WhitelistCatalog.INFRASTRUCTURE) rules[normalizeDomain(d)] = RuleType.FORCE_ALLOW

            // ── FINAL BLOCKS PASS ──
            // It goes AFTER infrastructure and uses FORCE_BLOCK on purpose: since DomainRuleTrie prevents a normal
            // rule from weakening a parent FORCE_ALLOW (e.g. googleapis.com, googleusercontent.com, ggpht.com),
            // FORCE_BLOCK guarantees that dangerous subdomains (tenor.googleapis.com,
            // webcache.googleusercontent.com, yt3.ggpht.com, etc.) ALWAYS beat INFRASTRUCTURE, and no custom app
            // can uncover them.
            //
            // Both go together because they are the same idea: non-kosher content living inside something that is
            // otherwise needed. See alwaysBlockedInAppDomains.
            for (d in alwaysBlockedInAppDomains(custom)) rules[normalizeDomain(d)] = RuleType.FORCE_BLOCK

            for (d in WhitelistCatalog.BLOCK_ALWAYS) rules[normalizeDomain(d)] = RuleType.FORCE_BLOCK

            return rules
        }

        /**
         * Per-device whitelist mode DNS rules.
         *
         * Precedence (from lowest to highest priority in the map + Trie resolution):
         *  1. Shared CDNs (ALLOW, if `includeSharedCdn == true`)
         *  2. `allow` domains of each enabled app (not `noweb`), validated with `DomainSafety`
         *  3. `extraAllowDomains` (e.g. Play store contributions), validated with `DomainSafety`
         *  4. `catalog.globalAllow` (allowed for the whole phone), validated with `DomainSafety`
         *  5. `WhitelistCatalog.INFRASTRUCTURE` (FORCE_ALLOW: Google push, Play, NTP, OCSP, captive portal)
         *  6. Fixed factory non-kosher domains of `WhitelistCatalog.APPS` (`block`) -> FORCE_BLOCK
         *  7. `extraBlockDomains` -> FORCE_BLOCK
         *  8. `block` domains of EVERY app in `catalog.apps` -> FORCE_BLOCK
         *  9. `catalog.globalBlock` (forbidden for the whole phone) -> FORCE_BLOCK
         * 10. `WhitelistCatalog.BLOCK_ALWAYS` -> FORCE_BLOCK
         */
        fun buildWhitelistModeRules(
            catalog: WhitelistCatalogIo.DeviceWhitelistCatalog,
            includeSharedCdn: Boolean,
            extraAllowDomains: Collection<String> = emptyList(),
            extraBlockDomains: Collection<String> = emptyList(),
            rejected: MutableList<String>? = null
        ): Map<String, RuleType> {
            val rules = mutableMapOf<String, RuleType>()

            if (includeSharedCdn) {
                for (d in WhitelistCatalog.SHARED_CDN) {
                    val norm = normalizeDomain(d)
                    if (norm.isNotEmpty()) rules[norm] = RuleType.ALLOW
                }
            }

            fun putSafeAllow(raw: String) {
                val (clean, why) = DomainSafety.cleanAndValidateAllow(raw)
                if (clean == null) {
                    if (why != null) rejected?.add("$raw ($why)")
                    return
                }
                rules[clean] = RuleType.ALLOW
            }

            for (app in catalog.apps) {
                if (app.status != WhitelistCatalogIo.STATUS_ENABLED) continue
                if (app.access == WhitelistCatalogIo.ACCESS_NOWEB) continue
                for (d in app.allow) putSafeAllow(d)
            }

            for (d in extraAllowDomains) putSafeAllow(d)
            for (d in catalog.globalAllow) putSafeAllow(d)

            for (d in WhitelistCatalog.INFRASTRUCTURE) {
                val norm = normalizeDomain(d)
                if (norm.isNotEmpty()) rules[norm] = RuleType.FORCE_ALLOW
            }

            // Factory non-kosher domains stay closed even over a parent INFRASTRUCTURE.
            for (entry in WhitelistCatalog.APPS) {
                for (d in entry.block) {
                    val norm = normalizeDomain(d)
                    if (norm.isNotEmpty()) rules[norm] = RuleType.FORCE_BLOCK
                }
            }
            for (d in extraBlockDomains) {
                val norm = normalizeDomain(d)
                if (norm.isNotEmpty()) rules[norm] = RuleType.FORCE_BLOCK
            }
            for (app in catalog.apps) {
                for (d in app.block) {
                    val norm = normalizeDomain(d)
                    if (norm.isNotEmpty()) rules[norm] = RuleType.FORCE_BLOCK
                }
            }
            for (d in catalog.globalBlock) {
                val norm = normalizeDomain(d)
                if (norm.isNotEmpty()) rules[norm] = RuleType.FORCE_BLOCK
            }
            for (d in WhitelistCatalog.BLOCK_ALWAYS) {
                val norm = normalizeDomain(d)
                if (norm.isNotEmpty()) rules[norm] = RuleType.FORCE_BLOCK
            }

            return rules
        }

        fun loadDefaultCatalog(context: Context): WhitelistCatalogIo.DeviceWhitelistCatalog {
            cachedDefaultCatalog?.let { return it }
            return try {
                val raw = context.applicationContext.assets.open(DEFAULT_CATALOG_ASSET)
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                val parsed = WhitelistCatalogIo.parseCatalogText(raw)
                val cat = if (parsed.ok && parsed.catalog != null) parsed.catalog else WhitelistCatalogIo.DeviceWhitelistCatalog()
                cachedDefaultCatalog = cat
                cat
            } catch (e: Exception) {
                android.util.Log.e("WhitelistManager", "Could not read $DEFAULT_CATALOG_ASSET: ${e.message}", e)
                WhitelistCatalogIo.DeviceWhitelistCatalog()
            }
        }

        fun releaseNowebOwnership(context: Context, packages: Set<String>) {
            if (packages.isEmpty()) return
            val p = PrefsHelper.getMdmPrefs(context.applicationContext)
            val owned = p.getStringSet(KEY_WHITELIST_NOWEB_OWNED, emptySet()) ?: emptySet()
            if (owned.any { it in packages }) {
                p.edit().putStringSet(KEY_WHITELIST_NOWEB_OWNED, owned - packages).apply()
            }
        }
    }

    private fun prefs() = PrefsHelper.getMdmPrefs(context)

    // ─────────────────────────────────────────────────────────────────────────
    // INTERRUPTORES
    // ─────────────────────────────────────────────────────────────────────────

    fun isEnabled(): Boolean = prefs().getBoolean(KEY_ENABLED, false)

    /** Simulation ON by default: see point 3 of the header. */
    fun isSimulation(): Boolean = prefs().getBoolean(KEY_SIMULATION, true)

    fun isSharedCdnAllowed(): Boolean = prefs().getBoolean(KEY_ALLOW_SHARED_CDN, true)

    fun setEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_ENABLED, enabled).apply()
        // Turning it off clears the audit: old data describes another configuration and confuses more than helps.
        if (!enabled) clearAudit()
        reconcileWhitelistNoweb()
        reload()
        if (enabled) {
            org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PER-DEVICE WHITELIST CATALOG
    // ─────────────────────────────────────────────────────────────────────────

    fun hasSavedDeviceCatalog(): Boolean =
        !prefs().getString(KEY_DEVICE_WHITELIST_JSON, null).isNullOrBlank()

    fun getDeviceCatalog(): WhitelistCatalogIo.DeviceWhitelistCatalog {
        val raw = prefs().getString(KEY_DEVICE_WHITELIST_JSON, null)
        val parsed = WhitelistCatalogIo.fromJson(raw)
        return parsed ?: loadDefaultCatalog(context)
    }

    fun saveDeviceCatalog(
        catalog: WhitelistCatalogIo.DeviceWhitelistCatalog,
        reason: String = "manual_edit",
        createBackup: Boolean = true
    ): Boolean {
        val normalized = WhitelistCatalogIo.normalizeCatalog(catalog)
        val previous = getDeviceCatalog()
        if (createBackup && WhitelistCatalogIo.catalogsDiffer(previous, normalized)) {
            try {
                val deviceLabel = prefs().getString("device_name", "") ?: ""
                WhitelistBackupStore(context).saveSnapshot(
                    catalog = previous,
                    reason = reason,
                    deviceLabel = deviceLabel
                )
            } catch (e: Exception) {
                android.util.Log.w("WhitelistManager", "Could not save automatic backup: ${e.message}")
            }
        }
        prefs().edit()
            .putString(KEY_DEVICE_WHITELIST_JSON, WhitelistCatalogIo.toJson(normalized))
            .putLong(KEY_DEVICE_WHITELIST_UPDATED_AT, System.currentTimeMillis())
            .apply()
        reconcileWhitelistNoweb()
        reload()
        return true
    }

    fun resetDeviceCatalogToDefault(): Boolean {
        return saveDeviceCatalog(
            catalog = loadDefaultCatalog(context),
            reason = "reset_default",
            createBackup = true
        )
    }

    fun reconcileWhitelistNoweb() {
        try {
            val policyManager = PolicyManager(context)
            if (policyManager.isNivutSuspended()) return

            val ownedSaved = (prefs().getStringSet(KEY_WHITELIST_NOWEB_OWNED, emptySet()) ?: emptySet()).toMutableSet()
            val rawDesired = if (isEnabled()) {
                getDeviceCatalog().apps
                    .filter { it.status == WhitelistCatalogIo.STATUS_ENABLED && it.access == WhitelistCatalogIo.ACCESS_NOWEB }
                    .map { it.packageName }
                    .toSet()
            } else {
                emptySet()
            }
            val desired = EmbeddedBrowserDetector.filterOutAllowedWebViewApps(
                rawDesired,
                WebViewBlockManager.getAllAppModes(context)
            )

            val currentlyBlocked = WebViewBlockManager.getBlockedPackages(context)
            var changedOwned = false

            for (pkg in desired) {
                if (pkg !in currentlyBlocked) {
                    WebViewBlockManager.setBlocked(context, pkg, true)
                    if (ownedSaved.add(pkg)) changedOwned = true
                }
            }
            val toRelease = ownedSaved.filter { it !in desired }.toList()
            for (pkg in toRelease) {
                if (pkg !in WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES) {
                    WebViewBlockManager.setBlocked(context, pkg, false)
                }
                if (ownedSaved.remove(pkg)) changedOwned = true
            }
            if (changedOwned) {
                prefs().edit().putStringSet(KEY_WHITELIST_NOWEB_OWNED, HashSet(ownedSaved)).apply()
            }
        } catch (e: Exception) {
            android.util.Log.w("WhitelistManager", "reconcileWhitelistNoweb failed: ${e.message}")
        }
    }

    fun setSimulation(simulation: Boolean) {
        prefs().edit().putBoolean(KEY_SIMULATION, simulation).apply()
        reload()
    }

    fun setSharedCdnAllowed(allowed: Boolean) {
        prefs().edit().putBoolean(KEY_ALLOW_SHARED_CDN, allowed).apply()
        reload()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // DECISIONES POR APP
    // ─────────────────────────────────────────────────────────────────────────

    private fun readDecisions(): JSONObject =
        try { JSONObject(prefs().getString(KEY_DECISIONS, "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    private fun readDeviceDecisions(): JSONObject =
        try { JSONObject(prefs().getString(KEY_DEVICE_DECISIONS, "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    private fun readCustom(): JSONObject =
        try { JSONObject(prefs().getString(KEY_CUSTOM, "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    /** EFFECTIVE state: this device's own if it exists, otherwise the global. */
    fun stateOf(packageName: String): String =
        allDecisions()[packageName] ?: STATE_UNSET

    /** Only the fleet catalog, without the override. So the UI can say where it comes from. */
    fun globalStateOf(packageName: String): String =
        readDecisions().optString(packageName, STATE_UNSET).ifEmpty { STATE_UNSET }

    /** `null` if this device has no decision of its own for that app. */
    fun deviceStateOf(packageName: String): String? {
        val json = readDeviceDecisions()
        if (!json.has(packageName)) return null
        return json.optString(packageName, STATE_UNSET).ifEmpty { STATE_UNSET }
    }

    /**
     * All EFFECTIVE decisions, for the UI, the Trie and the report. The device override is applied over
     * the global catalog, so it is written second: the last write on the same key wins, as in the Trie.
     */
    fun allDecisions(): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val global = readDecisions()
        for (key in global.keys()) out[key] = global.optString(key, STATE_UNSET)
        val device = readDeviceDecisions()
        for (key in device.keys()) out[key] = device.optString(key, STATE_UNSET)
        return out
    }

    /**
     * ONE TAP: allow an app.
     *
     * It does the three things of the request in the same call, **in this order on purpose**: first the
     * decision is saved (so any later reconciliation sees the new state), then the Trie is reloaded (the
     * domains already resolve), and only then is the app unhidden. The other way round, the app would
     * appear visible for a moment still unable to resolve anything, the worst combination for the user: it
     * looks broken instead of blocked.
     *
     * Downloading from the managed store is enabled by adding the package to the local `allowedPackages`,
     * the existing mechanism (consumed by `LoginActivity`); that is done by the admin tool, and here it is
     * only recorded in the report so it can be reconciled.
     */
    fun allowApp(packageName: String): Boolean = setState(packageName, STATE_ALLOW)

    /** ONE TAP: forbid an app (hide + suspend + close its domains). */
    fun blockApp(packageName: String): Boolean = setState(packageName, STATE_BLOCK)

    /** Returns the app to "unmarked": it is not touched, but no domains are opened for it either. */
    fun unsetApp(packageName: String): Boolean = setState(packageName, STATE_UNSET)

    /**
     * ONE TAP, but ONLY FOR THIS DEVICE. Used by the device screen in the admin tool and by the phone's own
     * screen: tapping an app there cannot change the configuration of the whole fleet.
     *
     * `state` may be `unset`, and then the override is still saved (it stays "unmarked on this device",
     * overriding a global `allow`/`block`). To inherit the global catalog again there is `clearDeviceState`.
     */
    fun setDeviceState(packageName: String, state: String): Boolean =
        setState(packageName, state, deviceLevel = true)

    /** This device inherits again what the global catalog says for that app. */
    fun clearDeviceState(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        val json = readDeviceDecisions()
        if (!json.has(pkg)) return true
        // Capture the previous state BEFORE deleting the override so side effects see the real transition and
        // do not unhide manual blocks by the admin.
        val previous = stateOf(pkg)
        json.remove(pkg)
        prefs().edit().putString(KEY_DEVICE_DECISIONS, json.toString()).apply()
        reload()
        val effective = stateOf(pkg)
        if (effective == STATE_BLOCK) {
            org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
        }
        return try {
            applyAppSideEffects(pkg, effective, previous)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Replaces this device's overrides with what the admin tool sent.
     *
     * It replaces instead of merging, for the same reason as `replaceCustomApps`: merging makes it
     * impossible to REMOVE an override from the admin tool. The admin tool always sends the device's full map.
     */
    private fun jsonMapsEqual(existingRaw: String?, incoming: JSONObject): Boolean {
        val existing = try { JSONObject(existingRaw ?: "{}") } catch (_: Exception) { return false }
        if (existing.length() != incoming.length()) return false
        for (k in incoming.keys()) {
            if (!existing.has(k)) return false
            if (existing.optString(k, "") != incoming.optString(k, "")) return false
        }
        return true
    }

    fun replaceDeviceDecisions(json: String): Boolean {
        return try {
            val parsed = JSONObject(json)
            if (jsonMapsEqual(prefs().getString(KEY_DEVICE_DECISIONS, "{}"), parsed)) {
                return false
            }
            prefs().edit().putString(KEY_DEVICE_DECISIONS, parsed.toString()).apply()
            reload()
            true
        } catch (e: Exception) {
            android.util.Log.e("WhitelistManager", "Invalid per-device overrides JSON: ${e.message}")
            false
        }
    }

    /**
     * Replaces the GLOBAL catalog with what the admin tool sent.
     *
     * It also fixes a bug nobody had looked at: `pullWhitelistConfig` only walked the packages present in
     * the received config, so **an app deleted from the catalog kept its old decision on the device
     * forever**. You forbade an app, removed it from the catalog, and it stayed hidden with no reason shown.
     * Replacing the whole map closes it: what is no longer there ends up `unset`, and `reconcileApps`
     * unhides it on the next Watchdog round (compare and correct).
     */
    fun replaceGlobalDecisions(json: String): Boolean {
        return try {
            val parsed = JSONObject(json)
            if (jsonMapsEqual(prefs().getString(KEY_DECISIONS, "{}"), parsed)) {
                return false
            }
            prefs().edit().putString(KEY_DECISIONS, parsed.toString()).apply()
            reload()
            true
        } catch (e: Exception) {
            android.util.Log.e("WhitelistManager", "Invalid global decisions JSON: ${e.message}")
            false
        }
    }

    private fun setState(packageName: String, state: String, deviceLevel: Boolean = false): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false

        // Critical apps are not forbidden even if the admin tool asks: leaving the device without Play Services
        // is leaving it without FCM, i.e. with no way to receive the command that undoes the mistake. The call
        // is accepted and the block ignored, instead of failing silently.
        if (state == STATE_BLOCK && isNeverBlockable(pkg)) {
            android.util.Log.w("WhitelistManager", "Not forbidding $pkg: it is a critical app of the device")
            return false
        }

        val previous = stateOf(pkg)
        val key = if (deviceLevel) KEY_DEVICE_DECISIONS else KEY_DECISIONS
        val json = if (deviceLevel) readDeviceDecisions() else readDecisions()
        // In the DEVICE map, `unset` is stored explicitly: it must be able to override a global `allow`. In the
        // GLOBAL one the key is deleted, which is what it always did.
        if (state == STATE_UNSET && !deviceLevel) json.remove(pkg) else json.put(pkg, state)
        prefs().edit().putString(key, json.toString()).apply()

        reload()

        val effectiveState = stateOf(pkg)
        if (effectiveState == STATE_BLOCK) {
            org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
        }

        return try {
            // The effect on the app is decided with the EFFECTIVE state, not the one just written: if the global
            // catalog says `block` and this device writes `unset`, the right thing is to unhide, not "do nothing".
            applyAppSideEffects(pkg, effectiveState, previous)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isNeverBlockable(packageName: String): Boolean {
        if (packageName == context.packageName) return true
        if (WhitelistCatalog.NEVER_BLOCK_PACKAGES.contains(packageName)) return true
        return try {
            AppController(context).isCritical(packageName)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * The "apps" side of the one tap: hide/suspend when forbidding, unhide when allowing.
     *
     * With Nivut suspended nothing in the system is touched: suspension promises a literally free device and
     * hiding an app would break it (same rule as `PolicyManager.deferIfSuspended`). The decision is still
     * saved and `reconcileApps` applies it on resume.
     */
    private fun readWhitelistHiddenPkgs(): MutableSet<String> =
        (prefs().getStringSet(KEY_WHITELIST_HIDDEN_PKGS, emptySet()) ?: emptySet()).toMutableSet()

    private fun saveWhitelistHiddenPkgs(pkgs: Set<String>) {
        prefs().edit().putStringSet(KEY_WHITELIST_HIDDEN_PKGS, HashSet(pkgs)).apply()
    }

    private fun markWhitelistHidden(pkg: String) {
        val set = readWhitelistHiddenPkgs()
        if (set.add(pkg)) saveWhitelistHiddenPkgs(set)
    }

    private fun unmarkWhitelistHidden(pkg: String) {
        val set = readWhitelistHiddenPkgs()
        if (set.remove(pkg)) saveWhitelistHiddenPkgs(set)
    }

    private fun applyAppSideEffects(packageName: String, state: String, previous: String = STATE_UNSET) {
        val policyManager = PolicyManager(context)
        if (policyManager.isNivutSuspended()) {
            android.util.Log.i("WhitelistManager", "Nivut suspended: $packageName saved but not applied")
            return
        }
        if (!isInstalled(packageName)) return

        val controller = AppController(context)
        when (state) {
            STATE_BLOCK -> {
                controller.hideApp(packageName, true)
                controller.suspendApp(packageName, true)
                markWhitelistHidden(packageName)
            }
            STATE_ALLOW -> {
                // ONLY what the whitelist had closed is unhidden. If the administrator hid this app by hand from the
                // Applications section, that is a different intent and is not overridden here.
                controller.hideApp(packageName, false)
                controller.suspendApp(packageName, false)
                unmarkWhitelistHidden(packageName)
            }
            STATE_UNSET -> {
                // Going back to "unmarked" does not touch the app... UNLESS we came from `block` or it is registered in
                // KEY_WHITELIST_HIDDEN_PKGS, in which case the whitelist hid it and must unhide it. That way an app the
                // administrator hid BY HAND from the Applications section is not unhidden by passing through here.
                if (previous == STATE_BLOCK || packageName in readWhitelistHiddenPkgs()) {
                    controller.hideApp(packageName, false)
                    controller.suspendApp(packageName, false)
                    unmarkWhitelistHidden(packageName)
                }
            }
        }
    }

    private fun isInstalled(packageName: String): Boolean = try {
        val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            @Suppress("DEPRECATION")
            android.content.pm.PackageManager.GET_UNINSTALLED_PACKAGES
        }
        context.packageManager.getPackageInfo(packageName, flags)
        true
    } catch (e: Exception) {
        false
    }

    /**
     * Compares each app's real state against the saved decision and corrects only what differs. Same
     * pattern as `AppController.reconcileEmergencySuspend` and for the same reason: other mechanisms (the
     * 15-min Watchdog, an admin command, the Play Store flow) may unhide an app on their own, and without
     * reconciling nobody notices. Ordering "hide" once is not enough.
     *
     * It also unhides and unsuspends the apps registered in [KEY_WHITELIST_HIDDEN_PKGS] that are no longer
     * `block` (or were removed from the catalog) without touching manual blocks made by the administrator
     * from the Applications section.
     *
     * @return how many apps had to be corrected.
     */
    fun reconcileApps(): Int {
        val policyManager = PolicyManager(context)
        if (policyManager.isNivutSuspended()) return 0
        val controller = AppController(context)
        val decisions = allDecisions()
        val trackedHidden = readWhitelistHiddenPkgs()
        var trackedChanged = false
        var fixed = 0

        for ((pkg, state) in decisions) {
            if (!isInstalled(pkg)) continue
            if (isNeverBlockable(pkg)) continue
            try {
                when (state) {
                    STATE_BLOCK -> {
                        if (!controller.isAppHidden(pkg)) {
                            controller.hideApp(pkg, true)
                            fixed++
                        }
                        if (!controller.isAppSuspended(pkg)) {
                            controller.suspendApp(pkg, true)
                            fixed++
                        }
                        if (trackedHidden.add(pkg)) trackedChanged = true
                    }
                    STATE_ALLOW -> {
                        if (controller.isAppHidden(pkg)) {
                            controller.hideApp(pkg, false)
                            fixed++
                        }
                        if (controller.isAppSuspended(pkg)) {
                            controller.suspendApp(pkg, false)
                            fixed++
                        }
                        if (trackedHidden.remove(pkg)) trackedChanged = true
                    }
                    STATE_UNSET -> {
                        if (pkg in trackedHidden) {
                            if (controller.isAppHidden(pkg)) {
                                controller.hideApp(pkg, false)
                                fixed++
                            }
                            if (controller.isAppSuspended(pkg)) {
                                controller.suspendApp(pkg, false)
                                fixed++
                            }
                            trackedHidden.remove(pkg)
                            trackedChanged = true
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Apps the whitelist previously hid/suspended but that are no longer marked `block` (e.g. deleted from
        // the global catalog or without override).
        val noLongerBlocked = trackedHidden.filter { decisions[it] != STATE_BLOCK }
        for (pkg in noLongerBlocked) {
            if (isNeverBlockable(pkg)) {
                trackedHidden.remove(pkg)
                trackedChanged = true
                continue
            }
            try {
                if (isInstalled(pkg)) {
                    if (controller.isAppHidden(pkg)) {
                        controller.hideApp(pkg, false)
                        fixed++
                    }
                    if (controller.isAppSuspended(pkg)) {
                        controller.suspendApp(pkg, false)
                        fixed++
                    }
                }
                trackedHidden.remove(pkg)
                trackedChanged = true
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        if (trackedChanged) {
            saveWhitelistHiddenPkgs(trackedHidden)
        }
        return fixed
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CUSTOM APPS (added from the admin tool)
    // ─────────────────────────────────────────────────────────────────────────

    data class CustomApp(
        val packageName: String,
        val label: String,
        val allow: List<String>,
        val block: List<String>,
        /**
         * Domains of the FACTORY catalog that the admin tool unblocked by hand. See `blockedDomainsOf`: it is
         * the only way to correct a catalog decision without recompiling, and it is needed because those lists
         * were written from documentation and not by measuring the app.
         */
        val unblock: List<String> = emptyList()
    )

    fun customApps(): List<CustomApp> {
        val json = readCustom()
        val out = mutableListOf<CustomApp>()
        for (key in json.keys()) {
            val obj = json.optJSONObject(key) ?: continue
            out.add(
                CustomApp(
                    packageName = key,
                    label = obj.optString("label", key),
                    allow = jsonArrayToList(obj.optJSONArray("allow")),
                    block = jsonArrayToList(obj.optJSONArray("block")),
                    unblock = jsonArrayToList(obj.optJSONArray("unblock"))
                )
            )
        }
        return out
    }

    /**
     * Replaces the whole custom catalog with what the admin tool sent.
     *
     * It replaces instead of merging on purpose: merging makes it impossible to DELETE an app from the
     * admin tool (it would stay on the device forever, and the tool would show a configuration that is not
     * the one in force). The admin tool always sends the full list.
     */
    fun replaceCustomApps(json: String): Boolean {
        return try {
            val parsed = JSONObject(json) // valida antes de guardar
            val encoded = parsed.toString()
            if (prefs().getString(KEY_CUSTOM, null) == encoded) {
                return false
            }
            prefs().edit().putString(KEY_CUSTOM, encoded).apply()
            reload()
            true
        } catch (e: Exception) {
            android.util.Log.e("WhitelistManager", "Invalid custom apps JSON: ${e.message}")
            false
        }
    }

    private fun jsonArrayToList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val v = array.optString(i, "").trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }

    // ─────────────────────────────────────────────────────────────────────────
    // TRIE CONSTRUCTION
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Rebuilds the Trie from preferences and publishes it. Cheap (dozens of entries) and called only when
     * something changes, never per DNS query.
     *
     * **The insertion order matters and is not cosmetic.** The Trie stores one rule per node, so the last
     * write on the same domain wins. It is inserted from lowest to highest priority:
     *   shared CDNs -> domains of allowed apps -> domains of forbidden apps -> infrastructure -> fixed blocks.
     * So `tenor.googleapis.com` (fixed block) beats `googleapis.com` (infrastructure) by being more
     * specific AND written later, and no custom app can accidentally open something BLOCK_ALWAYS closes.
     */
    fun reload() {
        val rejected = mutableListOf<String>()
        val rules = currentRules(rejected)
        if (rejected.isNotEmpty()) {
            android.util.Log.w(
                "WhitelistManager",
                "Dominios descartados por DomainSafety (${rejected.size}): ${rejected.take(15)}"
            )
        }
        publish(DomainRuleTrie.build(rules), isEnabled(), isSimulation())
    }

    /**
     * The rules in force NOW:
     * - If whitelist mode is ON: uses THIS device's own catalog (preloaded with `default_whitelist_catalog.txt`
     *   if not yet edited) + Play store contributions.
     * - If whitelist mode is OFF (normal blacklist mode): keeps the classic logic (`buildRules`) intact,
     *   without applying per-device blocks or lists.
     */
    private fun currentRules(rejected: MutableList<String>? = null): Map<String, RuleType> {
        if (isEnabled()) {
            val catalog = getDeviceCatalog()
            val catalogByPkg = catalog.apps.associateBy { it.packageName }
            val extraAllow = mutableListOf<String>()
            val extraBlock = mutableListOf<String>()
            try {
                val contribution = PlayStoreManager.whitelistContribution(context)
                for (pkg in contribution.allowedPackages) {
                    val catEntry = catalogByPkg[pkg]
                    if (catEntry == null || (catEntry.status == WhitelistCatalogIo.STATUS_ENABLED &&
                                catEntry.access != WhitelistCatalogIo.ACCESS_NOWEB)
                    ) {
                        WhitelistCatalog.entryFor(pkg)?.allow?.let { extraAllow.addAll(it) }
                    }
                    if (catEntry?.status != WhitelistCatalogIo.STATUS_BLOCKED) {
                        contribution.domainLists[pkg]?.let { dl ->
                            extraAllow.addAll(dl.allow)
                            extraBlock.addAll(dl.block)
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("WhitelistManager", "Play store: could not read its contribution: ${e.message}")
            }
            return withWhatsAppVideoBlocks(withWhatsAppGroupLinkBlocks(withMapsMediaBlocks(withSpotifyMediaBlocks(withWhatsAppMediaBlocks(
                buildWhitelistModeRules(
                    catalog = catalog,
                    includeSharedCdn = isSharedCdnAllowed(),
                    extraAllowDomains = extraAllow,
                    extraBlockDomains = extraBlock,
                    rejected = rejected
                )
            )))))
        }
        val (decisions, custom) = withPlayStore(allDecisions(), customApps().associateBy { it.packageName })
        return withWhatsAppVideoBlocks(withWhatsAppGroupLinkBlocks(withMapsMediaBlocks(withSpotifyMediaBlocks(withWhatsAppMediaBlocks(buildRules(decisions, custom, isSharedCdnAllowed()))))))
    }

    /**
     * Suma el bloqueo DNS de medios de WhatsApp ([WhatsAppMediaPolicy.BLOCK_DOMAINS], p. ej.
     * `mmg.whatsapp.net`) como FORCE_BLOCK cuando el interruptor está encendido. Sirve en modo
     * whitelist y en modo blacklist; una regla más específica le gana al ALLOW de `whatsapp.net`,
     * así que el chat de texto sigue funcionando.
     */
    private fun withWhatsAppMediaBlocks(base: Map<String, RuleType>): Map<String, RuleType> {
        if (!WhatsAppMediaPolicy.isEnabled(context)) return base
        val merged = HashMap(base)
        for (d in WhatsAppMediaPolicy.BLOCK_DOMAINS) {
            val norm = normalizeDomain(d)
            if (norm.isNotEmpty()) merged[norm] = RuleType.FORCE_BLOCK
        }
        return merged
    }

    /**
     * Suma el bloqueo DNS de imágenes/videos/Canvas de Spotify ([SpotifyMediaPolicy.BLOCK_DOMAINS])
     * como FORCE_BLOCK cuando el interruptor está encendido. Una regla más específica le gana al
     * ALLOW de `scdn.co`, así que el audio (p. ej. `audio-fa.scdn.co`) sigue funcionando y solo caen
     * los subdominios de imagen y video. Sirve en modo whitelist y en modo blacklist.
     */
    private fun withSpotifyMediaBlocks(base: Map<String, RuleType>): Map<String, RuleType> {
        if (!SpotifyMediaPolicy.isEnabled(context)) return base
        val merged = HashMap(base)
        for (d in SpotifyMediaPolicy.BLOCK_DOMAINS) {
            val norm = normalizeDomain(d)
            if (norm.isNotEmpty()) merged[norm] = RuleType.FORCE_BLOCK
        }
        return merged
    }

    /**
     * Adds the DNS blocking of Google Maps photos and Street View ([MapsMediaPolicy.BLOCK_DOMAINS])
     * as FORCE_BLOCK when the switch is on. A more specific rule beats the ALLOW of the parent
     * domain, so only these exact subdomains fall and the map, routing and location keep working.
     * Works in both whitelist and blacklist mode.
     */
    private fun withMapsMediaBlocks(base: Map<String, RuleType>): Map<String, RuleType> {
        if (!MapsMediaPolicy.isEnabled(context)) return base
        val merged = HashMap(base)
        for (d in MapsMediaPolicy.BLOCK_DOMAINS) {
            val norm = normalizeDomain(d)
            if (norm.isNotEmpty()) merged[norm] = RuleType.FORCE_BLOCK
        }
        return merged
    }

    /**
     * Adds the DNS blocking of WhatsApp group invite links ([WhatsAppGroupLinkPolicy.BLOCK_DOMAINS],
     * i.e. `chat.whatsapp.com`) as FORCE_BLOCK when the switch is on. Chat and calls are unaffected;
     * only the invite host is cut. Works in both whitelist and blacklist mode.
     */
    private fun withWhatsAppGroupLinkBlocks(base: Map<String, RuleType>): Map<String, RuleType> {
        if (!WhatsAppGroupLinkPolicy.isEnabled(context)) return base
        val merged = HashMap(base)
        for (d in WhatsAppGroupLinkPolicy.BLOCK_DOMAINS) {
            val norm = normalizeDomain(d)
            if (norm.isNotEmpty()) merged[norm] = RuleType.FORCE_BLOCK
        }
        return merged
    }

    /**
     * Adds the DNS layer of the selective WhatsApp video/GIF block ([WhatsAppVideoPolicy.BLOCK_DOMAINS],
     * i.e. the GIF sources `tenor.com` and `giphy.com`) as FORCE_BLOCK when the switch is on. The
     * folder-cleaning and accessibility layers live elsewhere; this is only the DNS part. Works in
     * both whitelist and blacklist mode.
     */
    private fun withWhatsAppVideoBlocks(base: Map<String, RuleType>): Map<String, RuleType> {
        if (!WhatsAppVideoPolicy.isEnabled(context)) return base
        val merged = HashMap(base)
        for (d in WhatsAppVideoPolicy.BLOCK_DOMAINS) {
            val norm = normalizeDomain(d)
            if (norm.isNotEmpty()) merged[norm] = RuleType.FORCE_BLOCK
        }
        return merged
    }

    /**
     * WHAT THE PLAY STORE ADDS TO THE WHITELIST.
     *
     * An app the store offers counts as ALLOWED (the domains the factory catalog or the admin tool know for
     * it are opened), and one with "domains" access adds its own lists as if it were a custom app. It only
     * ADDS:
     *  - it never overrides a "Forbid" (global or this device's): the store does not offer that app (see
     *    `PlayStoreManager.offered`) and, should that change, nothing is opened here either;
     *  - nothing is added with the store closed (it contributes no offered apps);
     *  - the store's `block` domains take the same path as the admin tool's, i.e. they are closed even if
     *    whitelist mode is off and beat permissions.
     */
    private fun withPlayStore(
        decisions: Map<String, String>,
        custom: Map<String, CustomApp>
    ): Pair<Map<String, String>, Map<String, CustomApp>> {
        val contribution = try {
            PlayStoreManager.whitelistContribution(context)
        } catch (e: Exception) {
            android.util.Log.w("WhitelistManager", "Play store: could not read its contribution: ${e.message}")
            return decisions to custom
        }
        if (contribution.allowedPackages.isEmpty()) return decisions to custom

        val mergedDecisions = LinkedHashMap(decisions)
        for (pkg in contribution.allowedPackages) {
            if (mergedDecisions[pkg] != STATE_BLOCK) mergedDecisions[pkg] = STATE_ALLOW
        }
        val mergedCustom = LinkedHashMap(custom)
        for ((pkg, lists) in contribution.domainLists) {
            if (decisions[pkg] == STATE_BLOCK) continue
            val prev = mergedCustom[pkg]
            mergedCustom[pkg] = if (prev == null) {
                CustomApp(packageName = pkg, label = pkg, allow = lists.allow, block = lists.block)
            } else {
                prev.copy(allow = prev.allow + lists.allow, block = prev.block + lists.block)
            }
        }
        return mergedDecisions to mergedCustom
    }

    /**
     * How many domains the whitelist has loaded right now.
     *
     * Computed by calling `buildRules` instead of adding the same lists by hand. Before, there were two
     * parallel counts and they had drifted apart: the old one ignored unmarked apps, which do contribute
     * their non-kosher blocks, so it would have shown fewer rules than are in force. It is cheap (dozens of
     * entries) and by construction cannot differ again.
     */
    fun ruleCount(): Int = currentRules().size
}

package org.nivut.app.mdm

import android.content.Context
import org.nivut.app.NivutApplication
import org.nivut.app.util.PrefsHelper

/**
 * Network (DNS) blocking of **Google Maps photos and Street View**, without breaking the map
 * itself, routing, or GPS. It cuts only the CDN hosts that serve place/business photos, user
 * photos and the Street View panorama tiles, leaving the vector map, directions and location
 * working.
 *
 * How it works:
 *  - The map tiles, routing and the Maps API live on hosts such as `maps.googleapis.com` and the
 *    `mt*.google.com` tile servers, which stay allowed. In the DNS trie
 *    ([org.nivut.app.dns.DomainRuleTrie]) a more specific `FORCE_BLOCK` rule beats the `ALLOW` of
 *    the parent domain, so here we block ONLY these exact subdomains and NEVER the whole
 *    `googleusercontent.com` or `googleapis.com` (that would break Maps and many other apps).
 *  - [WhitelistManager.currentRules] adds these domains as `FORCE_BLOCK` when the switch is on,
 *    in both whitelist and blacklist mode.
 *
 * Usage note:
 *  - It is worth clearing the Google Maps cache ONCE on the device after turning this on
 *    (Settings -> Apps -> Maps -> Storage -> Clear cache) to drop photos already downloaded;
 *    otherwise cached photos keep showing until the cache is refreshed.
 *
 * Known limits (DNS-only blocking; validate on a real phone):
 *  - A DNS block does not stop connections to a literal IP or encrypted DNS (DoH/DoT). The device
 *    filtering VPN mitigates this on another layer, but it is worth verifying.
 *  - If Google moves these images to a new host, it would have to be added here.
 */
object MapsMediaPolicy {

    const val KEY_ENABLED = "maps_block_photos"

    /**
     * Exact Google CDN subdomains that serve ONLY Maps photos and Street View panoramas. The map
     * tiles, routing and location APIs are NOT in this list and stay open.
     */
    val BLOCK_DOMAINS: List<String> = listOf(
        // Place / business / user photos
        "lh3.googleusercontent.com",
        "lh4.googleusercontent.com",
        "lh5.googleusercontent.com",
        "lh6.googleusercontent.com",
        // Street View panorama tiles (ggpht)
        "geo0.ggpht.com",
        "geo1.ggpht.com",
        "geo2.ggpht.com",
        "geo3.ggpht.com",
        // Street View pixel / metadata endpoints
        "streetviewpixels-pa.googleapis.com",
        "cbks0.google.com",
        "cbks1.google.com"
    )

    fun isEnabled(context: Context): Boolean = try {
        NivutApplication.isStorageUnlocked(context) &&
            PrefsHelper.getMdmPrefs(context).getBoolean(KEY_ENABLED, false)
    } catch (_: Throwable) {
        false
    }

    fun setEnabled(context: Context, value: Boolean) {
        try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
        } catch (_: Throwable) {}
    }
}

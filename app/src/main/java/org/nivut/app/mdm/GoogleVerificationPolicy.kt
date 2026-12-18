package org.nivut.app.mdm

import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * GoogleVerificationPolicy: hermetic confinement engine for the Google Verification micro-viewer.
 *
 * WHAT PROBLEM IT SOLVES
 * On a kosher phone managed by Nivut, browsers are suspended to prevent free web browsing.
 *
 * When the user signs in or creates an account on a computer, Google may require a challenge by
 * scanning a QR code with the phone to validate the line:
 *   `https://accounts.google.com/devicephoneverification/begin?flow=browser&plt=...`
 * or a video selfie verification:
 *   `https://selfie.app.google/<id>` -> `https://myaccount.google.com/video-verification/...`
 *
 * This class is a PURE FUNCTION (no Android framework dependencies) that guarantees the micro-viewer's
 * WebView can only load and navigate legitimate Google verification screens, absolutely blocking any
 * attempt to escape to searches, YouTube, My Activity, account creation, general account management or
 * the open web.
 *
 * TWO THINGS TO KNOW BEFORE TOUCHING THIS
 * 1. **This WebView does NOT go through layer 2.** The DNS VPN excludes Nivut from its own tunnel
 *    (`addDisallowedApplication(packageName)` in `NivutVpnService`), and layer 3 ignores the app's own
 *    package events. So what this class decides is the ONLY barrier of the micro-viewer. When in doubt,
 *    block.
 *
 * 2. **The QR-by-SMS flow ENDS IN AN SMS.** Google's page says so: "Your phone will open an SMS message
 *    with a code you need to send to verify your phone" (`/devicephoneverification/consent`, "Send SMS"
 *    button). The button navigates to an `sms:` with Google's number and the code. An earlier version
 *    blocked every `sms:` as "external navigation", so **verification could never finish**. Now `sms:`
 *    is NOT a navigation (still `false` in [isNavigationAllowed]): it is a separate request, accepted
 *    only from a `/devicephoneverification` page ([isSmsHandoffContext]), fully validated
 *    ([parseSmsHandoff]) and handed to the Messages app with the draft prepared. The user sends it
 *    themself from Messages: nothing leaves without them seeing it.
 */
object GoogleVerificationPolicy {

    /** Official Google Play Services package (the only receiver allowed for the FIDO2/Passkeys handoff). */
    const val GMS_PACKAGE = "com.google.android.gms"

    /** Main authentication host and QR-by-SMS challenges. */
    const val ALLOWED_NAV_HOST = "accounts.google.com"

    /** Video selfie verification and web approval host (confined routes only). */
    const val VIDEO_VERIFICATION_HOST = "myaccount.google.com"

    /** Host of Google's official shortener for video selfie QR codes. */
    const val SELFIE_SHORTLINK_HOST = "selfie.app.google"

    /** Host of Google's post-2SV intermediate screens (Digital Guide: `/web/...`, never an entry). */
    const val GDS_HOST = "gds.google.com"

    /** Google's official shortener (`g.co`), admitted ONLY for `/verifyaccount` and `/verify`. */
    const val G_CO_HOST = "g.co"

    /** `www.google.com` / `google.com`: admitted ONLY for `/accounts/SetOSID` (SSO hop) and `/device` (code). */
    const val WWW_GOOGLE_HOST = "www.google.com"
    private const val APEX_GOOGLE_HOST = "google.com"

    /** Official destination of `g.co/verifyaccount` to approve sign-ins from another device. */
    const val WEB_APPROVAL_URL = "https://myaccount.google.com/webapproval"

    /** Official destination of `google.com/device` to enter verification codes from another device. */
    const val DEVICE_CODE_URL = "https://accounts.google.com/device"

    /** Google SSO cookie host for accounts (only the exact `/accounts/SetSID` redirector). */
    private const val YOUTUBE_ACCOUNTS_HOST = "accounts.youtube.com"

    /** Exact SSO cookie redirectors (WebView hops only, never entry or subresource). */
    private const val SET_OSID_PATH = "/accounts/setosid"
    private const val SET_SID_PATH = "/accounts/setsid"

    /**
     * Official list of 186 Google ccTLD suffixes (`google.com/supported_domains`, without `com`). Only used
     * for the exact hop `https://accounts.google.<ccTLD>/accounts/SetSID` during international login (e.g.
     * `co.il`, `com.br`, `co.uk`).
     */
    private val GOOGLE_CCTLD_SUFFIXES = setOf(
        "ad", "ae", "al", "am", "as", "at", "az", "ba", "be", "bf", "bg", "bi", "bj", "bs", "bt",
        "by", "ca", "cat", "cd", "cf", "cg", "ch", "ci", "cl", "cm", "cn", "co.ao", "co.bw",
        "co.ck", "co.cr", "co.id", "co.il", "co.in", "co.jp", "co.ke", "co.kr", "co.ls", "co.ma",
        "co.mz", "co.nz", "co.th", "co.tz", "co.ug", "co.uk", "co.uz", "co.ve", "co.vi", "co.za",
        "co.zm", "co.zw", "com.af", "com.ag", "com.ar", "com.au", "com.bd", "com.bh", "com.bn",
        "com.bo", "com.br", "com.bz", "com.co", "com.cu", "com.cy", "com.do", "com.ec", "com.eg",
        "com.et", "com.fj", "com.gh", "com.gi", "com.gt", "com.hk", "com.jm", "com.kh", "com.kw",
        "com.lb", "com.ly", "com.mm", "com.mt", "com.mx", "com.my", "com.na", "com.ng", "com.ni",
        "com.np", "com.om", "com.pa", "com.pe", "com.pg", "com.ph", "com.pk", "com.pr", "com.py",
        "com.qa", "com.sa", "com.sb", "com.sg", "com.sl", "com.sv", "com.tj", "com.tr", "com.tw",
        "com.ua", "com.uy", "com.vc", "com.vn", "cv", "cz", "de", "dj", "dk", "dm", "dz", "ee",
        "es", "fi", "fm", "fr", "ga", "ge", "gg", "gl", "gm", "gr", "gy", "hn", "hr", "ht", "hu",
        "ie", "im", "iq", "is", "it", "je", "jo", "kg", "ki", "kz", "la", "li", "lk", "lt", "lu",
        "lv", "md", "me", "mg", "mk", "ml", "mn", "mu", "mv", "mw", "ne", "nl", "no", "nr", "nu",
        "pl", "pn", "ps", "pt", "ro", "rs", "ru", "rw", "sc", "se", "sh", "si", "sk", "sm", "sn",
        "so", "sr", "st", "td", "tg", "tl", "tm", "tn", "to", "tt", "vu", "ws"
    )

    private fun isOfficialGoogleCcTldAccountsHost(host: String): Boolean {
        if (!host.startsWith("accounts.google.")) return false
        return host.substring("accounts.google.".length) in GOOGLE_CCTLD_SUFFIXES
    }

    /** Selfie shortener: exactly one short segment (`/8p6kt`), never arbitrary subpaths. */
    private val SELFIE_SHORTLINK_PATH_REGEX = Regex("^/[A-Za-z0-9_-]{3,64}$")

    /** Only `/video-verification` (or `/u/0/video-verification`) and its subpaths. */
    private val VIDEO_VERIFICATION_PATH_REGEX = Regex("^(/u/[0-9]+)?/video-verification(/.*)?$")

    /** Only `/webapproval` (or `/u/0/webapproval`), the official destination of `g.co/verifyaccount`. */
    private val WEB_APPROVAL_PATH_REGEX = Regex("^(/u/[0-9]+)?/webapproval(/.*)?$")

    /** Mandatory post-2SV interstitials at `myaccount.google.com/interstitials/...` (never entry or camera). */
    private val MYACCOUNT_INTERSTITIAL_PATH_REGEX = Regex("^(/u/[0-9]+)?/interstitials(/.*)?$")

    /** Official age verification at `myaccount.google.com/age-verification...` (destination of `g.co/verifyage`, never camera). */
    private val AGE_VERIFICATION_PATH_REGEX = Regex("^(/u/[0-9]+)?/age-verification(/.*)?$")

    /** Offline 2SV security code at `myaccount.google.com/signinoptions/two-step-verification/security-code...` (destination of `g.co/sc`, never the general `/signinoptions`). */
    private val SECURITY_CODE_PATH_REGEX = Regex("^(/u/[0-9]+)?/signinoptions/two-step-verification/security-code(/.*)?$")

    /** Pantallas intermedias post-2SV en `gds.google.com/web/...` (`/web/chip`, `/web/passkey`, `/web/recoveryoptions`, etc.). */
    private val GDS_WEB_PATH_REGEX = Regex("^/web(/.*)?$")

    /** Exact verification routes on `g.co` (never other arbitrary `g.co` shorteners). */
    private val G_CO_VERIFY_PATHS = setOf(
        "/verifyaccount",
        "/verifyaccount/",
        "/verify",
        "/verify/",
        "/signin-selfie",
        "/signin-selfie/",
        "/sc",
        "/sc/",
        "/recover",
        "/recover/",
        "/verifyage",
        "/verifyage/"
    )

    /** Shortener with a verification code issued by Google (`g.co/verify/<code>` -> `accounts.google.com/shorturl?ns=1&sc=<code>`). */
    private val G_CO_VERIFY_TOKEN_PATH_REGEX = Regex("^/verify/[A-Za-z0-9_-]{3,64}/?$", RegexOption.IGNORE_CASE)

    /** Verification shortener at `accounts.google.com/shorturl?ns=1&sc=...` and its expired-link screen. */
    private const val SHORTURL_PATH = "/shorturl"
    private const val SHORTURL_ERROR_PATH = "/shorturl/error"
    private val SHORTURL_CODE_REGEX = Regex("^[A-Za-z0-9_-]{3,128}$")
    private val SHORTURL_NS_REGEX = Regex("^[A-Za-z0-9_-]{1,16}$")

    /** Exact device-code verification routes on `google.com` / `www.google.com`. */
    private val GOOGLE_DEVICE_PATHS = setOf(
        "/device",
        "/device/"
    )

    /** Internal Boq/Wiz subresources of `myaccount.google.com` needed to render confined screens. */
    private val MYACCOUNT_RESOURCE_BOQ_REGEX = Regex("^(/u/[0-9]+)?/_/.*$")

    private fun isVideoVerificationPath(pathLower: String): Boolean =
        VIDEO_VERIFICATION_PATH_REGEX.matches(pathLower)

    private fun isWebApprovalPath(pathLower: String): Boolean =
        WEB_APPROVAL_PATH_REGEX.matches(pathLower)

    private fun isMyAccountInterstitialPath(pathLower: String): Boolean =
        MYACCOUNT_INTERSTITIAL_PATH_REGEX.matches(pathLower)

    private fun isAgeVerificationPath(pathLower: String): Boolean =
        AGE_VERIFICATION_PATH_REGEX.matches(pathLower)

    private fun isSecurityCodePath(pathLower: String): Boolean =
        SECURITY_CODE_PATH_REGEX.matches(pathLower)

    private fun isAllowedGCoPath(canonicalPath: String, pathLower: String): Boolean =
        pathLower in G_CO_VERIFY_PATHS || G_CO_VERIFY_TOKEN_PATH_REGEX.matches(canonicalPath)

    private fun isValidAccountsShortUrl(parsed: ParsedUri): Boolean {
        if (parsed.canonicalPath.lowercase(Locale.ROOT) != SHORTURL_PATH) return false
        val query = parsed.rawQuery ?: return false
        var hasValidCode = false
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = (if (eq >= 0) pair.substring(0, eq) else pair).lowercase(Locale.ROOT)
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            when (key) {
                "sc" -> {
                    if (!SHORTURL_CODE_REGEX.matches(value)) return false
                    hasValidCode = true
                }
                "ns" -> {
                    if (!SHORTURL_NS_REGEX.matches(value)) return false
                }
            }
        }
        return hasValidCode
    }

    /**
     * ENTRY path prefixes in [ALLOWED_NAV_HOST] accepted when starting a session from the QR scanner,
     * manual entry or an external Intent. The intermediate login steps (`ServiceLogin`, `CheckCookie`,
     * `SetOSID`, `SetSID`, `gds.google.com/web`, post-2SV interstitials) are NOT here: they are only
     * allowed as hops inside the WebView in [isNavigationAllowed].
     */
    private val ENTRY_PATH_PREFIXES = listOf(
        // IAP / QR device and phone number verification challenge
        "/devicephoneverification",
        // Modern v3 sign-in challenges (prompt, sms, totp, passkey, select)
        "/v3/signin/challenge",
        // Classic v2 sign-in challenges
        "/signin/challenge",
        "/signin/v2/challenge",
        // Legitimate account recovery challenges
        "/signin/recovery",
        "/signin/recovery/challenge",
        "/v3/signin/recovery/challenge",
        // Embedded Google Play Services setup flows
        "/embedded/setup",
        // Intermediate security verification
        "/speedbump/gapverify",
        // Verification by code from another device (`google.com/device`)
        "/device",
        "/o/oauth2/device"
    )

    /**
     * Canonical path prefixes allowed in [ALLOWED_NAV_HOST] during navigation. Evaluated on the normalized
     * path and requiring a segment boundary ('/' or '?').
     */
    private val ALLOWED_PATH_PREFIXES = ENTRY_PATH_PREFIXES + listOf(
        // Minimal sign-in flow required before video-verification / webapproval
        "/servicelogin",
        "/accounts/servicelogin",
        "/serviceloginauth",
        "/accounts/serviceloginauth",
        "/interactivelogin",
        "/accountchooser",
        "/addsession",
        "/accounts/addsession",
        "/v3/signin/identifier",
        "/v3/signin/continue",
        "/v3/signin/confirmidentifier",
        "/v3/signin/accountchooser",
        "/v3/signin/signinchooser",
        "/v3/signin/recoveryidentifier",
        "/v3/signin/reauth",
        "/v3/signin/sl/pwd",
        "/v3/signin/recovery",
        // Post-2SV interstitials and result screens (avoids getting stuck on Next)
        "/v3/signin/speedbump",
        "/v3/signin/interstitial",
        "/v3/signin/rejected",
        "/v3/signin/disabled",
        "/v3/signin/deletedaccount",
        "/v3/signin/unknownerror",
        "/v3/signin/error",
        "/signin/v2/identifier",
        "/signin/v2/sl/pwd",
        "/signin/v2/continue",
        "/signin/v2/speedbump",
        "/signin/v2/rejected",
        "/signin/v2/disabled",
        "/signin/v2/recoveryidentifier",
        "/signin/v2/signinchooser",
        "/signin/v2/reauth",
        "/signin/v2/recovery",
        "/signin/v2/usernamerecovery",
        "/signin/usernamerecovery",
        "/signin/continue",
        "/signin/newfeatures",
        "/speedbump",
        // Device code consent (`accounts.google.com/o/oauth2/device/usercode`)
        "/signin/oauth/id",
        "/signin/oauth/consent",
        "/signin/oauth/approval",
        "/signin/oauth/v2/consentsummary",
        "/signin/oauth/error",
        "/setosid",
        SET_OSID_PATH,
        "/setsid",
        SET_SID_PATH,
        // Google Auth session handlers and cookie validation
        "/checkcookie",
        "/accounts/checkcookie"
    )

    /** Exact routes allowed in [ALLOWED_NAV_HOST] (without opening the whole `/v3/signin/...` subtree). */
    private val ALLOWED_EXACT_PATHS = setOf(
        "/v3/signin"
    )

    /** The root of QR verification: the only place from which an `sms:` is accepted. */
    private const val DEVICE_PHONE_VERIFICATION_ROOT = "/devicephoneverification"

    /** Routes expressly FORBIDDEN inside [ALLOWED_NAV_HOST], even if they matched something general. */
    private val FORBIDDEN_PATH_PREFIXES = listOf(
        "/signup",          // Creación de nuevas cuentas
        "/createaccount",   // Creación de nuevas cuentas alternativa
        "/v3/signin/signup",
        "/signin/v2/signup",
        "/lifecycle",       // Flujos de registro/alta alternativos
        "/manageaccount",   // Gestión de cuenta / datos personales
        "/myaccount",       // Redirección a myaccount
        "/tos",             // Términos externos (redirige a policies.google.com)
        "/logout",          // Cierre externo no controlado
        "/b"                // Selector multi-cuenta que conduce a gestión general (/b/0/...)
    )

    /**
     * Hosts of subresources indispensable to render Google's UI (closure/Wiz scripts, stylesheets, fonts,
     * authentication APIs).
     */
    private val ALLOWED_RESOURCE_HOSTS = setOf(
        "accounts.google.com",
        "www.gstatic.com",
        "ssl.gstatic.com",
        "fonts.gstatic.com",
        "apis.google.com"
    )

    /** Domain suffixes for subresources (never for navigation). */
    private val ALLOWED_RESOURCE_SUFFIXES = listOf(
        ".gstatic.com",
        ".googleapis.com",
        ".googleusercontent.com"
    )

    /** Content domains explicitly blocked as subresources (they close YouTube images, videos, ads and history). */
    private val FORBIDDEN_RESOURCE_DOMAINS = listOf(
        "youtube.com",
        "youtu.be",
        "ytimg.com",
        "googlevideo.com",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "google-analytics.com",
        "myactivity.google.com",
        "ogs.google.com",
        "support.google.com",
        "policies.google.com",
        "photos.google.com",
        "mail.google.com",
        "drive.google.com",
        "maps.google.com",
        "news.google.com",
        "search.google.com",
        "timeline.google.com",
        "takeout.google.com"
    )

    /**
     * Subresources (XHR, scripts, styles, images) the page may request from `accounts.google.com`. They are
     * NOT navigation: the main bar stays tied to [ALLOWED_PATH_PREFIXES].
     *
     * Google apps (Wiz/boq) talk to their server through `<app root>/_/<App>/data/batchexecute`: the v3
     * challenge calls `/v3/signin/_/AccountsSignInUi/data/batchexecute`, which does NOT start with
     * `/v3/signin/challenge`, and got a 403: the screen drew and could not respond. So the root of each
     * confined app and the `/_/` tree (statics and Google RPC) are allowed. `/checkcookie` and
     * `/servicelogin` stay out of this list: they are redirectors (`continue=`) and are not needed as a
     * subresource.
     */
    private val ALLOWED_ACCOUNTS_RESOURCE_ROOTS = listOf(
        "/_/",
        "/devicephoneverification/",
        "/v3/signin/",
        "/signin/v2/",
        "/signin/challenge/",
        "/signin/recovery/",
        "/signin/oauth/",
        "/embedded/setup/",
        "/speedbump/",
        "/o/oauth2/device/"
    )

    /** Exact service routes (lowercase) the sign-in UI requests as a subresource. */
    private val ALLOWED_ACCOUNTS_RESOURCE_EXACT = setOf(
        "/devicephoneverification",
        "/device",
        "/o/oauth2/device",
        "/generate_204",
        "/favicon.ico",
        "/listaccounts",
        "/rotatecookies",
        "/accounts/checkconnection",
        "/accounts/getsessionstate",
        "/accounts/listaccounts",
        "/cspreport"
    )

    /** Names of Google authenticated session cookies (only presence is detected, a value is never logged). */
    private val GOOGLE_AUTH_COOKIE_NAMES = setOf(
        "SID",
        "HSID",
        "SSID",
        "OSID",
        "__Secure-1PSID",
        "__Secure-3PSID",
        "__Secure-OSID"
    )

    data class ParsedUri(
        val scheme: String,
        val host: String?,
        val port: Int,
        val canonicalPath: String,
        val rawQuery: String?
    )

    /**
     * Parses and validates strictly per RFC 3986 with no ambiguous fallbacks. It firmly rejects:
     * - Control characters or whitespace
     * - Presence of '@' (userinfo / credentials in the authority)
     * - Backslashes '\'
     * - Traversal escape characters '%2e' / '%2E' or separators '%2f' / '%2F'
     */
    fun parseStrictUri(url: String?): ParsedUri? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()

        // 1. Reject control characters or unencoded whitespace
        for (ch in trimmed) {
            if (ch <= ' ' || ch == '\\') return null
        }

        // 2. about:blank estricto
        if (trimmed == "about:blank") {
            return ParsedUri("about", null, -1, "blank", null)
        }

        // 3. Forbid userinfo in the authority (e.g. https://user:pass@evil.com). An '@' before the path slash
        // indicates malicious userinfo.
        val doubleSlashIdx = trimmed.indexOf("://")
        if (doubleSlashIdx > 0) {
            val authorityStart = doubleSlashIdx + 3
            val slashIdx = trimmed.indexOf('/', authorityStart)
            val questionIdx = trimmed.indexOf('?', authorityStart)
            val authorityEnd = listOf(slashIdx, questionIdx)
                .filter { it >= 0 }
                .minOrNull() ?: trimmed.length
            val authority = trimmed.substring(authorityStart, authorityEnd)
            if (authority.contains("@")) {
                return null // Rechazo estricto de P1-01
            }
        }

        // 4. Parseo estricto con java.net.URI
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https") return null // Único esquema permitido además de about:blank

        if (uri.userInfo != null) return null // Doble verificación de userinfo

        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val port = uri.port // -1 si no fue especificado

        // 5. Normalizar la ruta y validar traversal
        val rawPath = uri.rawPath ?: "/"
        val lowerRawPath = rawPath.lowercase(Locale.ROOT)

        // Rechazar codificaciones sospechosas de traversal o backslashes
        if (lowerRawPath.contains("%2e") || lowerRawPath.contains("%2f") || lowerRawPath.contains("%5c")) {
            return null
        }

        // Rechazar segmentos de traversal (/.. o /.)
        val segments = rawPath.split('/')
        if (segments.any { it == ".." || it == "." }) {
            return null
        }

        // Canonical normalization (resolves . and ..)
        val normalizedUri = uri.normalize()
        val canonicalPath = normalizedUri.rawPath ?: "/"

        if (!canonicalPath.startsWith("/")) {
            return null
        }

        return ParsedUri(scheme, host, port, canonicalPath, uri.rawQuery)
    }

    /**
     * Can the WebView NAVIGATE to this URL?
     *
     * Maximum hermeticity rules:
     * - https:// scheme or exact about:blank
     * - Exact canonical host: `accounts.google.com` (challenges, device code and minimal login),
     *   `selfie.app.google/<id>` (video selfie QR shortlink),
     *   `g.co/verifyaccount` or `g.co/verify` (web approval on another device),
     *   `myaccount.google.com` ONLY at `/video-verification...`, `/webapproval...`, `/interstitials...` or
     *   `/accounts/SetOSID`,
     *   `gds.google.com/web...` (post-2SV interstitials of Google Digital Guide),
     *   `www.google.com` ONLY at `/accounts/SetOSID` or `/device` (and `google.com/device`),
     *   or exact hop `/accounts/SetSID` on `accounts.youtube.com` / `accounts.google.<ccTLD>`
     * - Standard port 443 or unspecified (-1)
     * - No userinfo or authority ambiguity
     * - Normalized path matching an authorized prefix with a segment delimiter
     * - Not matching any forbidden route (account creation, management, etc.)
     *
     * `sms:` and `blob:` return `false` on purpose: they are not WebView navigations.
     */
    fun isNavigationAllowed(url: String?): Boolean {
        if (url == null) return false
        val parsed = parseStrictUri(url) ?: return false

        if (parsed.scheme == "about") {
            return parsed.canonicalPath == "blank"
        }

        if (parsed.scheme != "https") return false
        if (parsed.port != -1 && parsed.port != 443) return false

        val host = parsed.host ?: return false
        val pathLower = parsed.canonicalPath.lowercase(Locale.ROOT)

        return when {
            host == ALLOWED_NAV_HOST -> {
                // 1. Check segment boundaries on forbidden routes
                for (forbidden in FORBIDDEN_PATH_PREFIXES) {
                    if (pathLower == forbidden || pathLower.startsWith("$forbidden/") || pathLower.startsWith("$forbidden?")) {
                        return false
                    }
                }

                // 2. Verification QR shortlink (`accounts.google.com/shorturl?ns=1&sc=...`) and its error
                if (isValidAccountsShortUrl(parsed) || pathLower == SHORTURL_ERROR_PATH) return true

                // 3. Rutas exactas permitidas (ej. /v3/signin)
                if (pathLower in ALLOWED_EXACT_PATHS) return true

                // 4. Check segment boundaries on allowed routes
                ALLOWED_PATH_PREFIXES.any { allowed ->
                    pathLower == allowed || pathLower.startsWith("$allowed/") || pathLower.startsWith("$allowed?")
                }
            }
            host == SELFIE_SHORTLINK_HOST -> SELFIE_SHORTLINK_PATH_REGEX.matches(parsed.canonicalPath)
            // g.co: exclusively the official account verification links (`verify/<code>`, `verifyaccount`, `sc`, `recover`, `signin-selfie`, `verifyage`).
            host == G_CO_HOST -> isAllowedGCoPath(parsed.canonicalPath, pathLower)
            // myaccount.google.com: video-verification, webapproval, age-verification, security-code, intersticiales post-2SV o /accounts/SetOSID.
            host == VIDEO_VERIFICATION_HOST -> isVideoVerificationPath(pathLower) ||
                    isWebApprovalPath(pathLower) ||
                    isAgeVerificationPath(pathLower) ||
                    isSecurityCodePath(pathLower) ||
                    isMyAccountInterstitialPath(pathLower) ||
                    pathLower == SET_OSID_PATH
            // gds.google.com: pantallas intermedias post-2SV (chip, passkey, recoveryoptions).
            host == GDS_HOST -> GDS_WEB_PATH_REGEX.matches(pathLower)
            // www.google.com / google.com: ONLY the exact hop /accounts/SetOSID or /device (never search or home).
            host == WWW_GOOGLE_HOST -> pathLower == SET_OSID_PATH || pathLower in GOOGLE_DEVICE_PATHS
            host == APEX_GOOGLE_HOST -> pathLower in GOOGLE_DEVICE_PATHS
            // International SSO cookie binary hops (only the exact path /accounts/SetSID; never pages or videos).
            host == YOUTUBE_ACCOUNTS_HOST || isOfficialGoogleCcTldAccountsHost(host) -> pathLower == SET_SID_PATH
            else -> false
        }
    }

    /**
     * Is this URL a legitimate ENTRY point to start the micro-viewer (QR scanner, manual entry or external
     * Intent)?
     *
     * Stricter than [isNavigationAllowed]: it rejects `about:blank` and all intermediate sign-in steps,
     * post-2SV interstitials or SSO cookie hops (`ServiceLogin`, `/v3/signin`, `CheckCookie`, `SetOSID`,
     * `SetSID`, `gds.google.com`, `myaccount.google.com/interstitials`), which can only be traversed as
     * internal WebView hops after opening a genuine verification.
     */
    fun isEntryUrlAllowed(url: String?): Boolean {
        if (url == null) return false
        if (!isNavigationAllowed(url)) return false
        val parsed = parseStrictUri(url) ?: return false
        if (parsed.scheme != "https") return false
        val host = parsed.host ?: return false
        val pathLower = parsed.canonicalPath.lowercase(Locale.ROOT)

        return when (host) {
            ALLOWED_NAV_HOST -> isValidAccountsShortUrl(parsed) || ENTRY_PATH_PREFIXES.any { allowed ->
                pathLower == allowed || pathLower.startsWith("$allowed/") || pathLower.startsWith("$allowed?")
            }
            SELFIE_SHORTLINK_HOST -> SELFIE_SHORTLINK_PATH_REGEX.matches(parsed.canonicalPath)
            VIDEO_VERIFICATION_HOST -> isVideoVerificationPath(pathLower) ||
                    isWebApprovalPath(pathLower) ||
                    isAgeVerificationPath(pathLower) ||
                    isSecurityCodePath(pathLower)
            G_CO_HOST -> isAllowedGCoPath(parsed.canonicalPath, pathLower)
            WWW_GOOGLE_HOST, APEX_GOOGLE_HOST -> pathLower in GOOGLE_DEVICE_PATHS
            else -> false
        }
    }

    /**
     * Can a subframe (`iframe`) navigate to this URL? It allows the same confined navigations as
     * [isNavigationAllowed] plus only the internal reCAPTCHA frames (`https://www.google.com/recaptcha/...`),
     * keeping their external links (Privacy/Terms -> `policies.google.com`) blocked.
     */
    fun isSubframeNavigationAllowed(url: String?): Boolean {
        if (isNavigationAllowed(url)) return true
        val parsed = parseStrictUri(url) ?: return false
        if (parsed.scheme != "https") return false
        if (parsed.port != -1 && parsed.port != 443) return false
        if (parsed.host != WWW_GOOGLE_HOST) return false
        return parsed.canonicalPath.lowercase(Locale.ROOT).startsWith("/recaptcha/")
    }

    // Only explicit base64 raster images (rejects data:image/svg+xml, data:text/html, etc.)
    private val ALLOWED_RASTER_DATA_IMAGE_REGEX = Regex(
        "^data:image/(png|jpeg|webp|gif);base64,[A-Za-z0-9+/]+={0,2}$",
        RegexOption.IGNORE_CASE
    )

    /**
     * Can the page download this subresource (JS, CSS, fonts, UI images, workers)?
     *
     * Restrictions:
     * - HTTPS on port 443 only (or raster data:image/(png|jpeg|webp|gif);base64,..., or blob: strictly
     *   originating from accounts.google.com / myaccount.google.com / gds.google.com)
     * - WSS is not allowed (unneeded WebSockets for this screen)
     * - Exact hosts or strictly authorized suffixes
     * - Absolute block of video, tracking and advertising domains
     */
    fun isResourceAllowed(url: String?): Boolean {
        if (url == null) return false
        val trimmed = url.trim()

        if (trimmed == "about:blank") return true

        // Allow only embedded base64 raster images (never SVG or HTML)
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            return ALLOWED_RASTER_DATA_IMAGE_REGEX.matches(trimmed)
        }

        // blob: workers used by Google's UI (CSP worker-src 'self' blob:)
        if (trimmed.startsWith("blob:", ignoreCase = true)) {
            for (ch in trimmed) {
                if (ch <= ' ' || ch == '\\') return false
            }
            val inner = parseStrictUri(trimmed.substring(5)) ?: return false
            if (inner.scheme != "https") return false
            if (inner.port != -1 && inner.port != 443) return false
            if (inner.canonicalPath.length <= 1) return false
            return inner.host == VIDEO_VERIFICATION_HOST ||
                    inner.host == ALLOWED_NAV_HOST ||
                    inner.host == GDS_HOST
        }

        // Parseo estricto
        val parsed = parseStrictUri(trimmed) ?: return false
        if (parsed.scheme != "https") return false
        if (parsed.port != -1 && parsed.port != 443) return false

        val host = parsed.host ?: return false
        val path = parsed.canonicalPath.lowercase(Locale.ROOT)

        // Explicit block of forbidden domains (YouTube, advertising, analytics)
        if (FORBIDDEN_RESOURCE_DOMAINS.any { host == it || host.endsWith(".$it") }) {
            return false
        }

        // accounts.google.com: only the roots of the confined apps and the `/_/` tree.
        if (host == ALLOWED_NAV_HOST) {
            for (forbidden in FORBIDDEN_PATH_PREFIXES) {
                if (path == forbidden || path.startsWith("$forbidden/") || path.startsWith("$forbidden?")) {
                    return false
                }
            }
            if (path in ALLOWED_ACCOUNTS_RESOURCE_EXACT) return true
            return ALLOWED_ACCOUNTS_RESOURCE_ROOTS.any { path.startsWith(it) }
        }

        // myaccount.google.com: only confined screens, `/_/` and minimal utilities.
        if (host == VIDEO_VERIFICATION_HOST) {
            return path == "/generate_204" ||
                    path == "/favicon.ico" ||
                    isVideoVerificationPath(path) ||
                    isWebApprovalPath(path) ||
                    isAgeVerificationPath(path) ||
                    isSecurityCodePath(path) ||
                    isMyAccountInterstitialPath(path) ||
                    MYACCOUNT_RESOURCE_BOQ_REGEX.matches(path)
        }

        // gds.google.com: Boq/Wiz subresources of the post-2SV intermediate screens (`/web/...`, `/_/`).
        if (host == GDS_HOST) {
            return path.startsWith("/_/") ||
                    GDS_WEB_PATH_REGEX.matches(path) ||
                    path == "/generate_204" ||
                    path == "/favicon.ico"
        }

        // selfie.app.google: only `/_/` statics and minimal utilities (never the 302 shortlink as a subresource).
        if (host == SELFIE_SHORTLINK_HOST) {
            return path.startsWith("/_/") ||
                    path == "/generate_204" ||
                    path == "/favicon.ico"
        }

        // g.co: only `/_/` statics and minimal utilities (never the 302 redirectors as a subresource).
        if (host == G_CO_HOST) {
            return path.startsWith("/_/") ||
                    path == "/generate_204" ||
                    path == "/favicon.ico"
        }

        // www.google.com: only BotGuard / reCAPTCHA needed during login (never /device or search).
        if (host == WWW_GOOGLE_HOST) {
            return path.startsWith("/recaptcha/") ||
                    path.startsWith("/js/bg/")
        }

        // google.com: bloqueado completamente como subrecurso.
        if (host == APEX_GOOGLE_HOST) {
            return false
        }

        // play.google.com: only the `/log` telemetry that Google's UI fires (never `/store`).
        if (host == "play.google.com") {
            return path == "/log" || path.startsWith("/log/")
        }

        // Host exacto permitido
        if (host in ALLOWED_RESOURCE_HOSTS) return true

        // Sufijos permitidos
        return ALLOWED_RESOURCE_SUFFIXES.any { host.endsWith(it) }
    }

    /** Is it an authorized video selfie verification URL on `myaccount.google.com`? */
    fun isVideoVerificationUrl(url: String?): Boolean {
        if (!isNavigationAllowed(url)) return false
        val parsed = parseStrictUri(url) ?: return false
        if (parsed.host != VIDEO_VERIFICATION_HOST) return false
        return isVideoVerificationPath(parsed.canonicalPath.lowercase(Locale.ROOT))
    }

    /**
     * Can the current page request camera access (`RESOURCE_VIDEO_CAPTURE`) in the WebView?
     *
     * Requires simultaneously:
     * - Exact origin `https://myaccount.google.com` (port -1 or 443)
     * - Current page at `/video-verification...` within `myaccount.google.com`
     */
    fun isVideoCaptureAllowed(originUrl: String?, pageUrl: String?): Boolean {
        if (originUrl.isNullOrBlank()) return false
        val trimmedOrigin = originUrl.trim()
        val normalizedOrigin = if (trimmedOrigin.endsWith("/")) trimmedOrigin else "$trimmedOrigin/"
        val parsedOrigin = parseStrictUri(normalizedOrigin) ?: return false
        if (parsedOrigin.scheme != "https") return false
        if (parsedOrigin.port != -1 && parsedOrigin.port != 443) return false
        if (parsedOrigin.host != VIDEO_VERIFICATION_HOST) return false
        if (parsedOrigin.canonicalPath != "/" || parsedOrigin.rawQuery != null) return false
        return isVideoVerificationUrl(pageUrl)
    }

    /**
     * Normalizes a link entered manually in the micro-viewer. Google often shows short links without a
     * scheme (`selfie.app.google/8p6kt`, `g.co/verifyaccount`, `google.com/device` or
     * `myaccount.google.com/video-verification/...`), so if `://` is missing for one of the allowed hosts
     * `https://` is prepended. Returns `null` if it does not pass [isEntryUrlAllowed].
     */
    fun normalizeManualInputUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val candidate = if ("://" !in trimmed) {
            val lower = trimmed.lowercase(Locale.ROOT)
            when {
                lower.startsWith("$SELFIE_SHORTLINK_HOST/") ||
                        lower.startsWith("$VIDEO_VERIFICATION_HOST/") ||
                        lower.startsWith("$ALLOWED_NAV_HOST/") ||
                        lower.startsWith("$G_CO_HOST/") ||
                        lower.startsWith("$WWW_GOOGLE_HOST/") -> "https://$trimmed"
                lower == "$APEX_GOOGLE_HOST/device" ||
                        lower == "$APEX_GOOGLE_HOST/device/" ||
                        lower.startsWith("$APEX_GOOGLE_HOST/device?") ->
                    "https://$WWW_GOOGLE_HOST" + trimmed.substring(APEX_GOOGLE_HOST.length)
                else -> trimmed
            }
        } else {
            trimmed
        }
        return candidate.takeIf { isEntryUrlAllowed(it) }
    }

    /**
     * Detects whether a `Cookie` header (e.g. from `CookieManager.getCookie(...)`) contains real
     * authenticated Google session cookies (`SID`, `OSID`, `__Secure-1PSID`, etc.), ignoring anonymous
     * cookies such as `NID` or `__Host-GAPS`. It never logs or returns values.
     */
    fun hasGoogleAuthSessionCookie(cookieHeader: String?): Boolean {
        if (cookieHeader.isNullOrBlank()) return false
        for (pair in cookieHeader.split(';')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = pair.substring(0, eq).trim()
            val value = pair.substring(eq + 1).trim()
            if (value.isNotEmpty() && name in GOOGLE_AUTH_COOKIE_NAMES) {
                return true
            }
        }
        return false
    }

    /**
     * Does the URL indicate that verification finished successfully?
     *
     * CRITICAL SECURITY: it MUST belong to an allowed navigation. It never evaluates loose substrings in
     * external URLs.
     */
    fun isVerificationSuccess(url: String?): Boolean {
        if (url == null) return false
        // 1. It must be an allowed navigation URL
        if (!isNavigationAllowed(url)) return false

        val parsed = parseStrictUri(url) ?: return false
        val pathLower = parsed.canonicalPath.lowercase(Locale.ROOT)
        val queryLower = parsed.rawQuery?.lowercase(Locale.ROOT) ?: ""

        return pathLower.endsWith("/success") ||
                pathLower.contains("/success/") ||
                pathLower.contains("/challenge/iap/success") ||
                queryLower.contains("flowcomplete=true") ||
                queryLower.contains("status=success")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Verification SMS
    // ─────────────────────────────────────────────────────────────────────────

    /** An SMS already built by Google, ready to be left as a draft in Messages. */
    data class SmsHandoff(val recipient: String, val body: String)

    /** A verification code fits comfortably; a long text is not a code. */
    private const val SMS_MAX_BODY_CHARS = 320

    /** E.164 allows up to 15 digits; short service numbers have 3 or more. */
    private const val SMS_MIN_DIGITS = 3
    private const val SMS_MAX_DIGITS = 15

    /**
     * Can an `sms:` be accepted while the WebView is on this page?
     *
     * Only from QR verification (`/devicephoneverification` and what hangs from it), and only if the page
     * itself is an allowed navigation. Any other screen (a sign-in challenge, `about:blank`, anything)
     * cannot open Messages.
     */
    fun isSmsHandoffContext(pageUrl: String?): Boolean {
        if (!isNavigationAllowed(pageUrl)) return false
        val parsed = parseStrictUri(pageUrl) ?: return false
        if (parsed.host != ALLOWED_NAV_HOST) return false
        val path = parsed.canonicalPath.lowercase(Locale.ROOT)
        return path == DEVICE_PHONE_VERIFICATION_ROOT ||
                path.startsWith("$DEVICE_PHONE_VERIFICATION_ROOT/")
    }

    /**
     * Validates an `sms:`/`smsto:` (RFC 5724) and returns recipient and text, or `null`.
     *
     * Accepted formats: `sms:+15551234567?body=ABC`, `smsto:+1555...?body=...`, `sms:+1555...;?&body=...`
     * and `sms:+1555...&body=...` (iOS ones), `sms://+1555...?body=...` and
     * `intent://+1555...#Intent;scheme=smsto;S.sms_body=...;end` (from that intent only number and text are
     * used). How Google builds its own could not be observed, so all known forms are accepted, with the
     * same rules.
     *
     * Rules, all on purpose:
     * - **A single recipient** of 3 to 15 digits (optional leading `+`; the visual separators `-`, `.`,
     *   `(`, `)` are removed). A comma list is rejected.
     * - The text is percent-decoded **without** turning `+` into a space (`URLDecoder` does, and a code
     *   containing `+` would reach Google changed, which then verifies nothing).
     * - Text up to [SMS_MAX_BODY_CHARS] characters and no control characters.
     * - Any malformed escape or invalid UTF-8: `null`.
     */
    fun parseSmsHandoff(url: String?): SmsHandoff? {
        if (url.isNullOrBlank()) return null
        val s = url.trim()
        if (s.length > 2048) return null
        for (ch in s) {
            if (ch < ' ' || ch == '\u007f') return null
        }

        val colon = s.indexOf(':')
        if (colon <= 0) return null
        val scheme = s.substring(0, colon).lowercase(Locale.ROOT)
        if (scheme == "intent") return parseIntentSmsHandoff(s.substring(colon + 1))
        if (scheme != "sms" && scheme != "smsto") return null

        var rest = s.substring(colon + 1)
        if (rest.startsWith("//")) rest = rest.substring(2)
        return parseSmsParts(rest, extraBody = null)
    }

    /**
     * An `intent:` that is really an SMS (`...#Intent;scheme=smsto;S.sms_body=...;end`): some pages open
     * Messages this way on Android. From the intent ONLY number and text are used; package, component,
     * action and any other extra are discarded, and what opens next is the same draft in the default SMS app.
     */
    private fun parseIntentSmsHandoff(afterScheme: String): SmsHandoff? {
        val hash = afterScheme.indexOf("#Intent;")
        if (hash < 0 || !afterScheme.endsWith(";end")) return null
        var ssp = afterScheme.substring(0, hash)
        if (ssp.startsWith("//")) ssp = ssp.substring(2)
        val fields = afterScheme.substring(hash + "#Intent;".length, afterScheme.length - ";end".length)
        var innerScheme: String? = null
        var body: String? = null
        for (field in fields.split(';')) {
            when {
                field.startsWith("scheme=") -> innerScheme = field.substring("scheme=".length).lowercase(Locale.ROOT)
                field.startsWith("S.sms_body=") -> body = percentDecode(field.substring("S.sms_body=".length)) ?: return null
            }
        }
        if (innerScheme != "sms" && innerScheme != "smsto") return null
        return parseSmsParts(ssp, extraBody = body)
    }

    /** Recipient + query of an `sms:` already without the scheme. */
    private fun parseSmsParts(rest: String, extraBody: String?): SmsHandoff? {
        // `?body=` is standard; `&body=` without `?` is the iOS 8+ variant.
        val q = rest.indexOf('?').let { if (it >= 0) it else rest.indexOf('&') }
        val recipientPart = if (q >= 0) rest.substring(0, q) else rest
        val query = if (q >= 0) rest.substring(q + 1) else ""

        // `;via=...` / `;?&body=` (iOS): everything after ';' is not the number.
        val semi = recipientPart.indexOf(';')
        val rawRecipient = if (semi >= 0) recipientPart.substring(0, semi) else recipientPart

        val decodedRecipient = percentDecode(rawRecipient) ?: return null
        if (decodedRecipient.contains(',')) return null
        val recipient = normalizeRecipient(decodedRecipient) ?: return null

        var body = extraBody ?: ""
        if (extraBody == null && query.isNotEmpty()) {
            for (param in query.split('&')) {
                if (param.isEmpty()) continue
                val eq = param.indexOf('=')
                val key = (if (eq >= 0) param.substring(0, eq) else param).lowercase(Locale.ROOT)
                if (key == "body" || key == "sms_body") {
                    body = percentDecode(if (eq >= 0) param.substring(eq + 1) else "") ?: return null
                    break
                }
            }
        }

        if (body.length > SMS_MAX_BODY_CHARS) return null
        for (ch in body) {
            if (ch < ' ' || ch == '\u007f') return null
        }

        return SmsHandoff(recipient, body)
    }

    private fun normalizeRecipient(raw: String): String? {
        val compact = StringBuilder()
        for (ch in raw.trim()) {
            when (ch) {
                ' ', '-', '.', '(', ')' -> continue
                else -> compact.append(ch)
            }
        }
        val s = compact.toString()
        val digits = if (s.startsWith("+")) s.substring(1) else s
        if (digits.length < SMS_MIN_DIGITS || digits.length > SMS_MAX_DIGITS) return null
        if (!digits.all { it in '0'..'9' }) return null
        return s
    }

    /** Strict `%XX` decoding in UTF-8, leaving `+` as `+`. */
    private fun percentDecode(s: String): String? {
        if (s.indexOf('%') < 0) return s
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '%') {
                if (i + 2 >= s.length) return null
                val hi = hexValue(s[i + 1])
                val lo = hexValue(s[i + 2])
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val bytes = ch.toString().toByteArray(StandardCharsets.UTF_8)
                out.write(bytes, 0, bytes.size)
                i++
            }
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** ASCII only: `Character.digit` also accepts digits from other alphabets. */
    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /**
     * Passkey / FIDO2 Hybrid (caBLE v2) over Bluetooth: the CTAP 2.2 standard encodes the CBOR payload in
     * decimal digits under `FIDO:/<digits>` (no host, slashes or query). It is delivered exclusively to
     * Google Play Services (`com.google.android.gms`), never to the WebView.
     */
    private val FIDO_HYBRID_URI_REGEX = Regex("^fido:/([0-9]{20,1024})$", RegexOption.IGNORE_CASE)

    /**
     * Validates and normalizes a Bluetooth Passkey QR (`FIDO:/<digits>`) returning lowercase
     * `fido:/<digits>` (to match GMS's `intent-filter`), or `null` if it contains hosts, letters,
     * parameters or any other invalid form.
     */
    fun parseFidoHybridUri(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        for (ch in trimmed) {
            if (ch <= ' ' || ch == '\\') return null
        }
        val match = FIDO_HYBRID_URI_REGEX.matchEntire(trimmed) ?: return null
        return "fido:/${match.groupValues[1]}"
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Utilities
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * The SHAPE of a rejected SMS request, without its content: digits -> `9`, letters -> `x`, the rest
     * (`:`, `?`, `=`, `&`, `;`, `%`, `#`...) as is. Example: `sms:+16505550123?body=G-123` ->
     * `sms:+99999999999?xxxx=x-999`. Enough to see in `logcat` what format Google used if it is ever not
     * recognized, without logging the code.
     */
    fun describeSmsShapeForLog(url: String?): String {
        if (url.isNullOrBlank()) return "(vacía)"
        val s = url.trim()
        val colon = s.indexOf(':')
        if (colon <= 0) return "(inválida)"
        val out = StringBuilder(s.substring(0, colon).lowercase(Locale.ROOT)).append(':')
        for (ch in s.substring(colon + 1).take(160)) {
            out.append(
                when {
                    ch in '0'..'9' -> '9'
                    ch.isLetter() -> 'x'
                    ch < ' ' -> '?'
                    else -> ch
                }
            )
        }
        return out.toString()
    }

    /** Chrome version used if the WebView does not publish its own. */
    private const val FALLBACK_CHROME_MAJOR = 130

    /** Major Chrome version of the device's WebView (or [FALLBACK_CHROME_MAJOR]). */
    fun extractChromeMajorVersion(defaultWebViewUa: String?): Int =
        defaultWebViewUa
            ?.let { Regex("Chrome/(\\d{2,4})\\.").find(it)?.groupValues?.getOrNull(1) }
            ?.toIntOrNull()
            ?.takeIf { it in 60..999 }
            ?: FALLBACK_CHROME_MAJOR

    /**
     * Chrome for Android User-Agent, in the "reduced" format Chrome sends since version 110
     * (`Linux; Android 10; K`), and with the REAL version of the device's WebView.
     *
     * It used to be fixed at `Chrome/120.0.0.0 ... NivutVerification`: older every month (Google starts
     * warning "outdated browser"), and with a custom brand no real browser carries. The `; wv` and
     * `Version/4.0` are removed from the WebView version, which are exactly what gives a WebView away.
     */
    fun chromeLikeUserAgent(defaultWebViewUa: String?): String {
        val major = extractChromeMajorVersion(defaultWebViewUa)
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/$major.0.0.0 Mobile Safari/537.36"
    }

    /**
     * `scheme://host/path`, without query or fragment, for logcat and the log the admin view sees. The
     * query is **never** logged: Google tokens (`plt`, `dsh`) and the SMS code travel there.
     */
    fun describeForLog(url: String?): String {
        if (url.isNullOrBlank()) return "(vacía)"
        val s = url.trim()
        val colon = s.indexOf(':')
        if (colon <= 0) return "(inválida)"
        val scheme = s.substring(0, colon).lowercase(Locale.ROOT)
        if (scheme == "sms" || scheme == "smsto" || scheme == "tel" || scheme == "mailto" ||
            scheme == "data" || scheme == "javascript" || scheme == "blob" || scheme == "fido"
        ) {
            return "$scheme:(oculto)"
        }
        val cut = s.indexOfAny(charArrayOf('?', '#')).let { if (it >= 0) s.substring(0, it) else s }
        return cut.take(120)
    }
}

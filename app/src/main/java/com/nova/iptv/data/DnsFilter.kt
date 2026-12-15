package com.nova.iptv.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Web ⚙ › DNS filter: an extra ad / tracker check run FIRST, before Nova's own bundled filter lists
 * (Web ⚙ › Ads & pop-ups), limited to the Web feature. Asks a chosen free public "blocking" DNS
 * resolver whether a domain is an ad / tracker; those resolvers update their own lists continuously,
 * so this can catch a domain that is new since Nova's bundled lists were last shipped. Nova's own
 * lists still run afterward either way — this is a first, fresher opinion, not a replacement.
 */
object DnsFilter {
    data class Provider(val id: String, val name: String, val host: String, val path: String = "dns-query")

    /**
     * Known free public DNS-over-HTTPS resolvers that filter ads / trackers / malware. Re-checked against
     * Nova's bundled list on every app start (see [init]) so the addresses used stay the ones shipped with
     * the current version, not ones that quietly went stale between updates.
     */
    val BUILT_IN_PROVIDERS = listOf(
        Provider("adguard", "AdGuard DNS", "dns.adguard-dns.com"),
        Provider("adguard_family", "AdGuard DNS Family", "family.adguard-dns.com"),
        Provider("cleanbrowsing_family", "CleanBrowsing · Family filter", "doh.cleanbrowsing.org", "doh/family-filter"),
        Provider("cleanbrowsing_security", "CleanBrowsing · Security filter", "doh.cleanbrowsing.org", "doh/security-filter"),
        Provider("cloudflare_family", "Cloudflare — 1.1.1.1 for Families", "family.cloudflare-dns.com"),
        Provider("quad9", "Quad9", "dns.quad9.net"),
        Provider("nextdns", "NextDNS", "dns.nextdns.io"),
        Provider("controld_family", "Control D · Family", "freedns.controld.com", "p2"),
        Provider("opendns_family", "OpenDNS FamilyShield", "doh.familyshield.opendns.com"),
        Provider("comodo", "Comodo Secure DNS", "dns.comodo.com"),
        Provider("alternate", "Alternate DNS", "dns.alternate-dns.com"),
        Provider("dns0_kids", "DNS0.eu · Kids", "kids.dns0.eu"),
    )

    private const val KEY_ON = "on"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_CUSTOM_HOST = "custom_host"
    private const val KEY_CUSTOM_PATH = "custom_path"

    val enabled = MutableStateFlow(false)
    val providerId = MutableStateFlow("adguard")
    val customHost = MutableStateFlow<String?>(null)
    val customPath = MutableStateFlow<String?>(null)

    private var prefs: android.content.SharedPreferences? = null
    private var client: OkHttpClient? = null
    private val cache = java.util.Collections.synchronizedMap(LinkedHashMap<String, Pair<Boolean, Long>>())
    private const val CACHE_MS = 30L * 60_000

    fun init(context: Context, http: OkHttpClient) {
        if (prefs != null) return
        prefs = context.getSharedPreferences("nova_dns_filter", Context.MODE_PRIVATE)
        client = http
        enabled.value = prefs?.getBoolean(KEY_ON, false) ?: false
        providerId.value = prefs?.getString(KEY_PROVIDER, "adguard") ?: "adguard"
        customHost.value = prefs?.getString(KEY_CUSTOM_HOST, null)
        customPath.value = prefs?.getString(KEY_CUSTOM_PATH, null)
        // "Assure in each starting that all DNS were updated as per the exact address": if a provider the
        // user picked no longer exists in this build's bundled list (renamed / retired upstream), fall back
        // to the default rather than silently querying a stale, possibly-dead address.
        if (customHost.value == null && BUILT_IN_PROVIDERS.none { it.id == providerId.value }) {
            providerId.value = "adguard"
            prefs?.edit()?.putString(KEY_PROVIDER, "adguard")?.apply()
        }
    }

    fun setEnabled(v: Boolean) { enabled.value = v; prefs?.edit()?.putBoolean(KEY_ON, v)?.apply() }

    fun setProvider(id: String) {
        providerId.value = id; customHost.value = null; customPath.value = null
        prefs?.edit()?.putString(KEY_PROVIDER, id)?.remove(KEY_CUSTOM_HOST)?.remove(KEY_CUSTOM_PATH)?.apply()
        cache.clear()
    }

    /** The small ✎ edit button: lets the user tweak the selected provider's address a little. */
    fun setCustomAddress(host: String?, path: String?) {
        customHost.value = host?.trim()?.takeIf { it.isNotEmpty() }
        customPath.value = path?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
        prefs?.edit()?.apply {
            if (customHost.value != null) putString(KEY_CUSTOM_HOST, customHost.value) else remove(KEY_CUSTOM_HOST)
            if (customPath.value != null) putString(KEY_CUSTOM_PATH, customPath.value) else remove(KEY_CUSTOM_PATH)
        }?.apply()
        cache.clear()
    }

    fun currentProvider(): Provider = BUILT_IN_PROVIDERS.find { it.id == providerId.value } ?: BUILT_IN_PROVIDERS[0]
    fun currentHost(): String = customHost.value ?: currentProvider().host
    fun currentPath(): String = customPath.value ?: currentProvider().path

    /**
     * Is [host] blocked by the chosen DNS resolver? A per-host result is kept for 30 min (plain map lookup —
     * no network — after the first check), so this never meaningfully slows repeat page loads. On any network
     * problem it fails OPEN (not blocked): this is an extra, earlier opinion, not the only line of defense —
     * Nova's own bundled filter lists (Web ⚙ › Ads & pop-ups) still run right afterward either way.
     */
    fun isBlocked(host: String?): Boolean {
        if (!enabled.value || host.isNullOrBlank()) return false
        val c = client ?: return false
        cache[host]?.let { (blocked, at) -> if (System.currentTimeMillis() - at < CACHE_MS) return blocked }
        val blocked = runCatching {
            val url = "https://${currentHost()}/${currentPath()}?name=$host&type=A"
            c.newCall(Request.Builder().url(url).header("Accept", "application/dns-json").build()).execute().use { r ->
                if (!r.isSuccessful) return@use false
                val json = JSONObject(r.body?.string().orEmpty())
                if (json.optInt("Status", 0) == 3) return@use true // NXDOMAIN — most of these resolvers sinkhole this way
                val answers = json.optJSONArray("Answer") ?: return@use false
                (0 until answers.length()).any { i ->
                    val a = answers.optJSONObject(i)?.optString("data", "").orEmpty()
                    a == "0.0.0.0" || a == "::" || a == "127.0.0.1"
                }
            }
        }.getOrDefault(false)
        cache[host] = blocked to System.currentTimeMillis()
        if (cache.size > 3000) cache.keys.take(1000).forEach { cache.remove(it) }
        return blocked
    }
}

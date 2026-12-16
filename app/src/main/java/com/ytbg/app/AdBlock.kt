package com.ytbg.app

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/** Network-level blocking of ad and ad-tracking requests made by the YouTube page. */
object AdBlock {

    private val EMPTY_JSON_BYTES = "{}".toByteArray(Charsets.UTF_8)

    private val BLOCKED_HEADERS = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Cache-Control" to "public, max-age=3600",
    )

    private val AD_HOSTS = arrayOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "adservice.google.com",
        "imasdk.googleapis.com",
        "google-analytics.com",
        "googletagmanager.com",
        "2mdn.net",
        "fundingchoicesmessages.google.com",
    )

    private val YOUTUBE_AD_PATHS = arrayOf(
        "/pagead/",
        "/api/stats/ads",
        "/api/stats/atr",
        "/ptracking",
        "/get_midroll_info",
    )

    fun isAd(uri: Uri): Boolean {
        val host = uri.host ?: return false
        for (domain in AD_HOSTS) {
            if (matchesDomain(host, domain)) return true
        }
        val path = uri.path ?: return false
        if (!matchesDomain(host, "youtube.com")) return false
        for (prefix in YOUTUBE_AD_PATHS) {
            if (path.startsWith(prefix)) return true
        }
        return false
    }

    /** Zero-allocation domain suffix check: matches exact host or any subdomain. */
    private fun matchesDomain(host: String, domain: String): Boolean {
        val diff = host.length - domain.length
        if (diff < 0) return false
        if (diff > 0 && host[diff - 1] != '.') return false
        return host.regionMatches(diff, domain, 0, domain.length, ignoreCase = true)
    }

    fun emptyResponse(): WebResourceResponse =
        WebResourceResponse(
            "application/json",
            "utf-8",
            200,
            "OK",
            BLOCKED_HEADERS,
            ByteArrayInputStream(EMPTY_JSON_BYTES),
        )
}

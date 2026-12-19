package com.ytbg.app

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/** Network-level blocking of ad and ad-tracking requests made by the YouTube page. */
object AdBlock {

    private val EMPTY_BYTES = ByteArray(0)
    private val EMPTY_JSON_BYTES = "{}".toByteArray(Charsets.UTF_8)
    // Standard 43-byte 1x1 transparent GIF89a.
    private val EMPTY_GIF_BYTES = byteArrayOf(
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
        0x80.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        0x21, 0xF9.toByte(), 0x04, 0x01, 0x00, 0x00, 0x00, 0x00,
        0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        0x02, 0x02, 0x44, 0x01, 0x00, 0x3B,
    )

    private val DEFAULT_BLOCKED_HEADERS = mapOf(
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
        // Telemetry: dozens of POSTs per minute competing with thumbnails on a slow VPN.
        "/youtubei/v1/log_event",
        "/api/stats/qoe",
        "/csi_204",
    )

    fun isAd(uri: Uri): Boolean {
        val host = uri.host ?: return false
        for (domain in AD_HOSTS) {
            if (matchesDomain(host, domain)) return true
        }
        val path = uri.path ?: return false
        if (matchesDomain(host, "play.google.com") && path.startsWith("/log")) return true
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

    /**
     * Returns a lightweight empty response matching the requested resource type and CORS origin
     * so credentialed fetches, scripts and tracking pixels complete instantly without retries.
     */
    fun emptyResponse(request: WebResourceRequest): WebResourceResponse {
        val headers = request.requestHeaders
        var origin: String? = null
        var accept: String? = null
        if (headers != null) {
            for ((k, v) in headers) {
                when {
                    k.equals("Origin", ignoreCase = true) -> origin = v
                    k.equals("Accept", ignoreCase = true) -> accept = v
                }
            }
        }
        val validOrigin = origin?.takeIf { it.isNotBlank() && it != "null" }
        val isPreflight = request.method.equals("OPTIONS", ignoreCase = true)
        val respHeaders = if (validOrigin != null || isPreflight) {
            buildMap {
                if (validOrigin != null) {
                    put("Access-Control-Allow-Origin", validOrigin)
                    put("Access-Control-Allow-Credentials", "true")
                    put("Vary", "Origin")
                } else {
                    put("Access-Control-Allow-Origin", "*")
                }
                if (isPreflight) {
                    put("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
                    put("Access-Control-Allow-Headers", "*")
                }
                put("Cache-Control", "public, max-age=3600")
            }
        } else {
            DEFAULT_BLOCKED_HEADERS
        }

        val path = request.url.path.orEmpty()
        val mime: String
        val body: ByteArray
        when {
            isPreflight -> {
                mime = "text/plain"
                body = EMPTY_BYTES
            }
            path.endsWith(".js", ignoreCase = true) -> {
                mime = "application/javascript"
                body = EMPTY_BYTES
            }
            path.endsWith(".css", ignoreCase = true) -> {
                mime = "text/css"
                body = EMPTY_BYTES
            }
            path.endsWith(".gif", ignoreCase = true) ||
                path.endsWith(".png", ignoreCase = true) ||
                path.endsWith(".jpg", ignoreCase = true) ||
                path.endsWith(".jpeg", ignoreCase = true) ||
                path.endsWith(".webp", ignoreCase = true) ||
                (accept?.startsWith("image/", ignoreCase = true) == true) -> {
                mime = "image/gif"
                body = EMPTY_GIF_BYTES
            }
            else -> {
                mime = "application/json"
                body = EMPTY_JSON_BYTES
            }
        }
        return WebResourceResponse(mime, "utf-8", 200, "OK", respHeaders, ByteArrayInputStream(body))
    }
}

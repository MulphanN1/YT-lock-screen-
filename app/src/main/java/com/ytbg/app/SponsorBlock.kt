package com.ytbg.app

import android.os.Handler
import android.os.Looper
import android.util.LruCache
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors

/** A part of a video to skip: start and end in seconds. */
typealias Segment = Pair<Double, Double>

/**
 * Segments to skip (sponsor reads, intros, talking in music videos...) from the community
 * SponsorBlock database, https://sponsor.ajay.app. Only a 4-character prefix of the video
 * id's hash is sent, so the server does not learn which video is playing.
 */
object SponsorBlock {

    val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")

    private const val API = "https://sponsor.ajay.app/api/skipSegments/"
    private const val TIMEOUT_MS = 6_000
    private const val MAX_CACHE_SIZE = 150

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Bounded LRU cache. */
    private val cache = LruCache<String, List<Segment>>(MAX_CACHE_SIZE)

    /** Deduplicates concurrent lookups for the same key, main thread only. */
    private val inFlight = HashMap<String, MutableList<(List<Segment>) -> Unit>>()

    /** Looks up the segments of [videoId] and calls [callback] on the main thread. */
    fun segments(videoId: String, categories: Set<String>, callback: (List<Segment>) -> Unit) {
        if (!VIDEO_ID.matches(videoId) || categories.isEmpty()) return
        val key = videoId + categories.sorted().joinToString(",", ":")
        cache.get(key)?.let {
            callback(it)
            return
        }
        inFlight[key]?.let { waiters ->
            waiters.add(callback)
            return
        }
        inFlight[key] = mutableListOf(callback)
        executor.execute {
            val result = fetch(videoId, categories)
            main.post {
                val waiters = inFlight.remove(key).orEmpty()
                // Only cache authoritative responses (HTTP 200 / 404); retry after transient network errors.
                if (result != null) {
                    cache.put(key, result)
                    waiters.forEach { it(result) }
                }
            }
        }
    }

    /** Returns segments, an empty list on HTTP 404, or null on network/server failure. */
    private fun fetch(videoId: String, categories: Set<String>): List<Segment>? {
        var connection: HttpURLConnection? = null
        return try {
            val prefix = MessageDigest.getInstance("SHA-256")
                .digest(videoId.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(4)
            val categoryParam = URLEncoder.encode(JSONArray(categories.toList()).toString(), "UTF-8")
            connection = (URL("$API$prefix?categories=$categoryParam").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
            }
            when (connection.responseCode) {
                HttpURLConnection.HTTP_OK ->
                    parse(connection.inputStream.bufferedReader().use { it.readText() }, videoId)
                HttpURLConnection.HTTP_NOT_FOUND ->
                    emptyList()
                else ->
                    null
            }
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun parse(json: String, videoId: String): List<Segment> {
        val videos = JSONArray(json)
        for (i in 0 until videos.length()) {
            val video = videos.getJSONObject(i)
            if (video.optString("videoID") != videoId) continue
            val segments = video.optJSONArray("segments") ?: return emptyList()
            return (0 until segments.length())
                .map { segments.getJSONObject(it) }
                .filter { it.optString("actionType", "skip") == "skip" }
                .mapNotNull { segment ->
                    val range = segment.optJSONArray("segment") ?: return@mapNotNull null
                    Segment(range.optDouble(0), range.optDouble(1))
                }
                .filter { it.first.isFinite() && it.second.isFinite() && it.second > it.first }
                .sortedBy { it.first }
        }
        return emptyList()
    }
}

package com.ytbg.app

import android.content.Context
import android.content.SharedPreferences

/** App settings. The keys are shared with res/xml/settings.xml. */
object Prefs {
    const val FILE = "ytbg"

    private const val KEY_ENABLED = "background_enabled"
    const val KEY_AD_BLOCK = "ad_block"
    const val KEY_AMBIENT = "ambient"
    const val KEY_AMBIENT_STRENGTH = "ambient_strength"
    const val KEY_LOW_QUALITY = "low_quality_background"
    const val KEY_RESUME = "resume_playback"
    const val KEY_NETWORK_RECOVERY = "network_recovery"
    const val KEY_SPONSOR_BLOCK = "sponsorblock"
    const val KEY_SPONSOR_CATEGORIES = "sponsorblock_categories"
    const val KEY_APP_LANGUAGE = "app_language"
    const val KEY_BG_CACHE_TRIM = "bg_cache_trim"
    const val KEY_FRESH_PAGE_VIDEOS = "fresh_page_videos"
    const val KEY_RENDERER_PRIORITY = "keep_renderer_priority"
    const val KEY_STALL_TIMEOUT_MS = "stall_timeout_ms"
    const val KEY_AMBIENT_INTERVAL_MS = "ambient_interval_ms"
    const val KEY_NO_FEED_PREVIEW = "no_feed_preview"
    private const val KEY_FORCE_CACHE_RELOAD = "force_cache_reload"
    private const val KEY_LAST_URL = "last_url"
    private const val KEY_LAST_POSITION = "last_position_ms"
    private const val KEY_LAST_UPDATE_CHECK = "last_update_check_ms"
    private const val KEY_DISMISSED_UPDATE_BUILD = "dismissed_update_build"
    private const val KEY_LATEST_KNOWN_BUILD = "latest_known_build"

    /** Keep in sync with the defaultValue in settings.xml. */
    val DEFAULT_SPONSOR_CATEGORIES = setOf("sponsor", "selfpromo", "interaction", "music_offtopic")

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isAdBlockEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_AD_BLOCK, true)

    fun isAmbientEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_AMBIENT, true)

    /** 0..1; the default must match settings.xml. */
    fun ambientStrength(context: Context): Float = prefs(context).getInt(KEY_AMBIENT_STRENGTH, 55) / 100f

    fun isLowQualityInBackground(context: Context): Boolean = prefs(context).getBoolean(KEY_LOW_QUALITY, true)

    fun isResumeEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_RESUME, true)

    fun isNetworkRecoveryEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NETWORK_RECOVERY, true)

    fun isSponsorBlockEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SPONSOR_BLOCK, true)

    fun sponsorCategories(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_SPONSOR_CATEGORIES, DEFAULT_SPONSOR_CATEGORIES) ?: DEFAULT_SPONSOR_CATEGORIES

    fun appLanguage(context: Context): String = prefs(context).getString(KEY_APP_LANGUAGE, "system") ?: "system"

    fun isBgCacheTrimEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_BG_CACHE_TRIM, true)

    fun freshPageVideos(context: Context): Int =
        prefs(context).getString(KEY_FRESH_PAGE_VIDEOS, "6")?.toIntOrNull()?.coerceAtLeast(0) ?: 6

    fun isRendererImportant(context: Context): Boolean = prefs(context).getBoolean(KEY_RENDERER_PRIORITY, true)

    fun isNoFeedPreview(context: Context): Boolean = prefs(context).getBoolean(KEY_NO_FEED_PREVIEW, true)

    fun stallTimeoutMs(context: Context): Long =
        prefs(context).getString(KEY_STALL_TIMEOUT_MS, "9000")?.toLongOrNull()?.coerceIn(3000L, 30000L) ?: 9000L

    fun ambientIntervalMs(context: Context): Int =
        prefs(context).getString(KEY_AMBIENT_INTERVAL_MS, "900")?.toIntOrNull()?.coerceIn(300, 3000) ?: 900

    fun requestForceCacheReload(context: Context) {
        prefs(context).edit().putBoolean(KEY_FORCE_CACHE_RELOAD, true).apply()
    }

    fun consumeForceCacheReload(context: Context): Boolean {
        val p = prefs(context)
        if (!p.getBoolean(KEY_FORCE_CACHE_RELOAD, false)) return false
        p.edit().putBoolean(KEY_FORCE_CACHE_RELOAD, false).apply()
        return true
    }

    /** Where to continue after the app was closed: the watch page and the position in it. */
    fun saveLastPlayback(context: Context, url: String, positionMs: Long) {
        prefs(context).edit()
            .putString(KEY_LAST_URL, url)
            .putLong(KEY_LAST_POSITION, positionMs)
            .apply()
    }

    fun lastPlaybackUrl(context: Context): String? = prefs(context).getString(KEY_LAST_URL, null)

    fun lastPlaybackPosition(context: Context): Long = prefs(context).getLong(KEY_LAST_POSITION, 0)

    fun lastUpdateCheckAt(context: Context): Long = prefs(context).getLong(KEY_LAST_UPDATE_CHECK, 0L)

    fun setLastUpdateCheckAt(context: Context, timeMs: Long) {
        prefs(context).edit().putLong(KEY_LAST_UPDATE_CHECK, timeMs).apply()
    }

    fun dismissedUpdateBuild(context: Context): Int = prefs(context).getInt(KEY_DISMISSED_UPDATE_BUILD, 0)

    fun setDismissedUpdateBuild(context: Context, buildNumber: Int) {
        prefs(context).edit().putInt(KEY_DISMISSED_UPDATE_BUILD, buildNumber).apply()
    }

    fun latestKnownBuild(context: Context): Int = prefs(context).getInt(KEY_LATEST_KNOWN_BUILD, 0)

    fun setLatestKnownBuild(context: Context, buildNumber: Int) {
        prefs(context).edit().putInt(KEY_LATEST_KNOWN_BUILD, buildNumber).apply()
    }
}

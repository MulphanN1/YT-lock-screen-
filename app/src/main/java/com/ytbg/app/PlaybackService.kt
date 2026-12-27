package com.ytbg.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.LruCache
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs

/**
 * Spotify-style media player for whatever the WebView is playing: notification, lock
 * screen and the system / control-panel media card. As a foreground service it also keeps
 * the process (and the WebView inside MainActivity) alive while the screen is off.
 *
 * It is a [MediaBrowserServiceCompat] because that is how the system and launchers such as
 * Huawei's control panel recognise music players.
 */
class PlaybackService : MediaBrowserServiceCompat(), PlayerBridge.Listener {

    private lateinit var session: MediaSessionCompat
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val main = Handler(Looper.getMainLooper())
    private val loader: ExecutorService = Executors.newFixedThreadPool(2)

    /** Pauses playback immediately when wired/Bluetooth headphones disconnect. */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && PlayerBridge.info.playing) {
                PlayerBridge.pause()
            }
        }
    }

    /** Tracks when the current WakeLock/WifiLock session started and for which video. */
    private var lockSessionStartedAt = 0L
    private var lastLockedVideoId: String? = null

    /** Releases CPU/Wi-Fi locks if playback stops advancing or hits the max continuous cap. */
    private val lockWatchdog = object : Runnable {
        override fun run() {
            if (!PlayerBridge.info.playing || !isShowing) {
                releaseAllLocks()
                return
            }
            val now = SystemClock.elapsedRealtime()
            val lastActive = maxOf(PlayerBridge.lastProgressAt, lockSessionStartedAt)
            val sessionElapsed = now - lockSessionStartedAt
            val idleElapsed = now - lastActive
            if (sessionElapsed >= WAKE_LOCK_TIMEOUT_MS || idleElapsed >= LOCK_STALE_TIMEOUT_MS) {
                releaseAllLocks()
                return
            }
            val nextCheck = minOf(
                LOCK_STALE_TIMEOUT_MS - idleElapsed,
                WAKE_LOCK_TIMEOUT_MS - sessionElapsed,
            ).coerceAtLeast(1_000L)
            main.postDelayed(this, nextCheck)
        }
    }

    /** Cover of the current track; [artworkKey] is the video it belongs to. */
    @Volatile
    private var artworkKey: String? = null
    private var artwork: Bitmap? = null

    /** Smaller, rounded copies of [artwork] for the widget and the Huawei notification layouts. */
    private var artworkSmall: Bitmap? = null
    private var artworkBig: Bitmap? = null

    /** Small LRU cache of prepared artwork bundles so Previous/repeat is instant. */
    private val artworkCache = LruCache<String, ArtworkBundle>(MAX_CACHED_ARTWORK)

    /** Title and channel from YouTube's oEmbed API, per video id (bounded LRU). */
    private val tracks = LruCache<String, Track>(MAX_CACHED_TRACKS)
    private var loadingTrack: String? = null

    @Volatile
    private var latestVideoId: String? = null

    private var lastMetadataKey: MetadataKey? = null
    private var lastNotificationKey: NotificationKey? = null

    private lateinit var audioManager: AudioManager
    private var hasFocus = false
    private var focusRequestedAt = 0L
    private var playStartedAt = 0L
    private var wasPlaying = false
    private var resumeOnFocusGain = false
    private val focusRequest = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributesCompat.Builder()
                .setUsage(AudioAttributesCompat.USAGE_MEDIA)
                .setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC)
                .build(),
        )
        .setOnAudioFocusChangeListener { onAudioFocusChange(it) }
        .build()

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createChannel()

        session = MediaSessionCompat(this, "YtBg").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    PlayerBridge.controller?.play()
                }

                override fun onPause() {
                    PlayerBridge.pause()
                }

                override fun onSkipToNext() {
                    PlayerBridge.controller?.next()
                }

                override fun onSkipToPrevious() {
                    PlayerBridge.controller?.previous()
                }

                override fun onSeekTo(pos: Long) {
                    PlayerBridge.controller?.seekTo(pos)
                }

                override fun onStop() {
                    close()
                }
            })
            setSessionActivity(openAppIntent())
            setMediaButtonReceiver(
                MediaButtonReceiver.buildMediaButtonPendingIntent(
                    this@PlaybackService,
                    PlaybackStateCompat.ACTION_PLAY_PAUSE,
                ),
            )
            setPlaybackToLocal(AudioManager.STREAM_MUSIC)
            isActive = true
        }
        sessionToken = session.sessionToken

        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytbg:playback").apply {
            setReferenceCounted(false)
        }
        // API 34+ treats WIFI_MODE_FULL_HIGH_PERF as a no-op; avoid high-power WIFI_MODE_FULL_LOW_LATENCY.
        wifiLock = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ytbg:playback")
                ?.apply { setReferenceCounted(false) }
        } else {
            null
        }

        ContextCompat.registerReceiver(
            this,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        PlayerBridge.addListener(this)
        render(PlayerBridge.info)
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot =
        BrowserRoot(BROWSER_ROOT, null)

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        // Nothing to browse: the music lives in the app's YouTube page.
        result.sendResult(mutableListOf())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            // Headset / watch / control-panel buttons, routed to the session callback above.
            Intent.ACTION_MEDIA_BUTTON -> MediaButtonReceiver.handleIntent(session, intent)
            ACTION_PLAY -> PlayerBridge.controller?.play()
            ACTION_PAUSE -> PlayerBridge.pause()
            ACTION_NEXT -> PlayerBridge.controller?.next()
            ACTION_PREVIOUS -> PlayerBridge.controller?.previous()
            ACTION_CLOSE -> {
                close()
                return START_NOT_STICKY
            }
            ACTION_DISMISS -> {
                // Swiped away: only possible while paused, so there is nothing to pause.
                if (!PlayerBridge.info.playing) hide()
                return START_NOT_STICKY
            }
        }
        // Every start must promote the service to foreground, even if it is already running.
        render(PlayerBridge.info)
        if (!promoteForeground(PlayerBridge.info)) {
            releaseAllLocks()
            stopSelf()
            return START_NOT_STICKY
        }
        // A media button can start the service after the app was closed: nothing to play then.
        if (PlayerBridge.controller == null) hide()
        return START_NOT_STICKY
    }

    private fun promoteForeground(info: PlaybackInfo): Boolean {
        return try {
            val notification = buildNotification(info)
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                },
            )
            isShowing = true
            lastNotificationKey = notificationKey(info)
            updateLocks(info)
            true
        } catch (e: Exception) {
            isShowing = false
            releaseAllLocks()
            Diagnostics.note(this, getString(R.string.diag_fgs_blocked))
            false
        }
    }

    @SuppressLint("MissingPermission")
    override fun onPlaybackChanged(info: PlaybackInfo) {
        render(info)
        PlayerWidget.update(this, PlayerWidget.State(title(info), artist(info), info.playing, artworkSmall))
        if (!isShowing) return
        val key = notificationKey(info)
        if (key == lastNotificationKey) return
        val notifications = NotificationManagerCompat.from(this)
        if (notifications.areNotificationsEnabled()) {
            try {
                notifications.notify(NOTIFICATION_ID, buildNotification(info))
                lastNotificationKey = key
            } catch (_: SecurityException) {
            } catch (_: RuntimeException) {
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The app was swiped away: the WebView is gone, nothing left to play.
        hide()
    }

    override fun onDestroy() {
        isShowing = false
        lastMetadataKey = null
        lastNotificationKey = null
        try {
            unregisterReceiver(noisyReceiver)
        } catch (_: IllegalArgumentException) {
        }
        PlayerWidget.update(this, null)
        PlayerBridge.removeListener(this)
        main.removeCallbacksAndMessages(null)
        loader.shutdownNow()
        abandonAudioFocus()
        session.isActive = false
        session.release()
        releaseAllLocks()
        super.onDestroy()
    }

    /** The "×" button: pause and hide the player. It comes back on the next play. */
    private fun close() {
        PlayerBridge.pause()
        abandonAudioFocus()
        hide()
    }

    private fun hide() {
        isShowing = false
        lastNotificationKey = null
        releaseAllLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun render(info: PlaybackInfo) {
        latestVideoId = info.videoId
        updateLocks(info)
        updateAudioFocus(info)
        loadTrack(info.videoId)
        loadArtwork(info)

        val metaKey = MetadataKey(title(info), artist(info), info.durationMs, artworkKey, artwork != null)
        if (metaKey != lastMetadataKey) {
            lastMetadataKey = metaKey
            session.setMetadata(metadata(info))
        }

        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackStateCompat.ACTION_SEEK_TO or
                        PlaybackStateCompat.ACTION_STOP,
                )
                .setState(
                    if (info.playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    info.positionMs,
                    if (info.playing) 1f else 0f,
                    info.updatedAt,
                )
                .build(),
        )
    }

    private fun notificationKey(info: PlaybackInfo): NotificationKey {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return NotificationKey(title(info), artist(info), info.playing, artworkKey, artwork != null, night)
    }

    private fun metadata(info: PlaybackInfo): MediaMetadataCompat =
        MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title(info))
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist(info))
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title(info))
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, artist(info))
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, info.durationMs)
            .apply {
                artwork?.let {
                    putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
                    putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, it)
                }
            }
            .build()

    private fun releaseAllLocks() {
        main.removeCallbacks(lockWatchdog)
        lastLockedVideoId = null
        lockSessionStartedAt = 0L
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: RuntimeException) {
        }
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: RuntimeException) {
        }
    }

    private fun updateLocks(info: PlaybackInfo) {
        if (!info.playing || !isShowing) {
            releaseAllLocks()
            return
        }
        val locksHeld = wakeLock?.isHeld == true
        val trackChanged = info.videoId != null && info.videoId != lastLockedVideoId
        if (!locksHeld || trackChanged) {
            lockSessionStartedAt = SystemClock.elapsedRealtime()
            lastLockedVideoId = info.videoId
            try {
                wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
            } catch (_: RuntimeException) {
            }
            try {
                wifiLock?.takeIf { !it.isHeld }?.acquire()
            } catch (_: RuntimeException) {
            }
            main.removeCallbacks(lockWatchdog)
            main.postDelayed(lockWatchdog, LOCK_STALE_TIMEOUT_MS)
        }
    }

    /**
     * Holding audio focus marks this app as the current player for the system media card.
     * Some WebView versions manage focus themselves; then taking it would pause the video,
     * so on the first sign of that we give up on audio focus for good and resume playback.
     */
    private fun updateAudioFocus(info: PlaybackInfo) {
        val now = SystemClock.elapsedRealtime()
        if (info.playing && !wasPlaying) playStartedAt = now
        if (!info.playing && wasPlaying && hasFocus && PlayerBridge.lastPauseByPage &&
            now - focusRequestedAt < FOCUS_GUARD_MS
        ) {
            focusConflict = true
            abandonAudioFocus()
            PlayerBridge.controller?.play()
        }
        wasPlaying = info.playing
        if (info.playing && !hasFocus && !focusConflict) {
            focusRequestedAt = now
            hasFocus = AudioManagerCompat.requestAudioFocus(audioManager, focusRequest) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun onAudioFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                if (resumeOnFocusGain) PlayerBridge.controller?.play()
                resumeOnFocusGain = false
            }
            // A call or a voice assistant: pause and continue afterwards.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (PlayerBridge.info.playing) {
                    resumeOnFocusGain = true
                    PlayerBridge.pause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                resumeOnFocusGain = false
                val lostAt = SystemClock.elapsedRealtime()
                main.postDelayed({
                    if (abs(playStartedAt - lostAt) < FOCUS_GUARD_MS) {
                        // Lost exactly when our own video started: that was the WebView.
                        focusConflict = true
                    } else if (PlayerBridge.info.playing) {
                        PlayerBridge.pause()
                    }
                }, FOCUS_GUARD_MS)
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: the system lowers our volume by itself.
        }
    }

    private fun abandonAudioFocus() {
        if (!hasFocus) return
        AudioManagerCompat.abandonAudioFocusRequest(audioManager, focusRequest)
        hasFocus = false
    }

    private fun submitWork(task: () -> Unit) {
        if (loader.isShutdown) return
        try {
            loader.execute(task)
        } catch (_: RejectedExecutionException) {
        }
    }

    /** Fetches the real title and channel once per video: the page title is just "YouTube". */
    private fun loadTrack(videoId: String?) {
        if (videoId == null || !SponsorBlock.VIDEO_ID.matches(videoId) || tracks.get(videoId) != null || videoId == loadingTrack) return
        loadingTrack = videoId
        submitWork {
            if (latestVideoId != videoId) {
                main.post { if (loadingTrack == videoId) loadingTrack = null }
                return@submitWork
            }
            val track = fetchTrack(videoId)
            main.post {
                if (loadingTrack == videoId) loadingTrack = null
                if (track != null) {
                    tracks.put(videoId, track)
                    if (track.title != null && PlayerBridge.info.videoId == videoId) {
                        onPlaybackChanged(PlayerBridge.info)
                    }
                }
            }
        }
    }

    private fun fetchTrack(videoId: String): Track? {
        var connection: HttpURLConnection? = null
        return try {
            val watchUrl = URLEncoder.encode("https://www.youtube.com/watch?v=$videoId", "UTF-8")
            connection = (URL("https://www.youtube.com/oembed?format=json&url=$watchUrl").openConnection()
                as HttpURLConnection).apply {
                connectTimeout = NETWORK_TIMEOUT_MS
                readTimeout = NETWORK_TIMEOUT_MS
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            Track(
                title = json.optString("title").ifBlank { null },
                // Auto-generated music channels are called "Artist - Topic".
                artist = json.optString("author_name").removeSuffix(" - Topic").ifBlank { null },
            )
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /** Downloads the cover once per video (off-main-thread scaling & rounding) and caches recent ones. */
    private fun loadArtwork(info: PlaybackInfo) {
        val validVideoId = info.videoId?.takeIf { SponsorBlock.VIDEO_ID.matches(it) }
        val safeArtworkUrl = info.artworkUrl?.takeIf { isAllowedArtworkUrl(it) }
        val key = validVideoId ?: safeArtworkUrl
        if (key == artworkKey) return
        artworkKey = key
        artwork = null
        artworkSmall = null
        artworkBig = null
        if (key == null) return

        artworkCache.get(key)?.let { cached ->
            artwork = cached.full
            artworkSmall = cached.small
            artworkBig = cached.big
            return
        }

        // hqdefault is 480x360 (matches MAX_ARTWORK_WIDTH directly) and always exists, avoiding
        // 404 round-trips and 3.7MB decodes of maxresdefault.jpg.
        val candidates = validVideoId?.let { id ->
            listOf(
                "https://i.ytimg.com/vi/$id/hqdefault.jpg",
                "https://i.ytimg.com/vi/$id/mqdefault.jpg",
            )
        } ?: listOfNotNull(safeArtworkUrl)
        if (candidates.isEmpty()) return

        submitWork {
            if (artworkKey != key) return@submitWork
            val bitmap = candidates.firstNotNullOfOrNull(::download) ?: return@submitWork
            if (artworkKey != key) return@submitWork
            val small = rounded(bitmap, SMALL_ARTWORK_WIDTH, 0.08f)
            val big = if (usePlayerLayout) rounded(bitmap, BIG_ARTWORK_WIDTH, 0.04f) else null
            val bundle = ArtworkBundle(bitmap, small, big)
            main.post {
                artworkCache.put(key, bundle)
                if (key != artworkKey) return@post
                artwork = bundle.full
                artworkSmall = bundle.small
                artworkBig = bundle.big
                onPlaybackChanged(PlayerBridge.info)
            }
        }
    }

    private fun download(url: String): Bitmap? {
        if (!isAllowedArtworkUrl(url)) return null
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = NETWORK_TIMEOUT_MS
                readTimeout = NETWORK_TIMEOUT_MS
                instanceFollowRedirects = false
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            connection.inputStream.use { BitmapFactory.decodeStream(it) }?.let { prepareArtwork(it) }
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Removes the black bars of YouTube's 4:3 thumbnails and limits the size: the bitmap
     * travels to the system with every notification and session update.
     */
    private fun prepareArtwork(bitmap: Bitmap): Bitmap {
        var result = bitmap
        if (result.width > 0 && result.width * 3 == result.height * 4) {
            val height = (result.width * 9 / 16).coerceAtLeast(1)
            val cropped = Bitmap.createBitmap(result, 0, (result.height - height) / 2, result.width, height)
            if (cropped !== result) result.recycle()
            result = cropped
        }
        if (result.width > MAX_ARTWORK_WIDTH) {
            val height = (result.height * MAX_ARTWORK_WIDTH / result.width).coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(result, MAX_ARTWORK_WIDTH, height, true)
            if (scaled !== result) result.recycle()
            result = scaled
        }
        return result
    }

    /** Scaled copy of [source] with rounded corners; [radius] is a fraction of the width. */
    private fun rounded(source: Bitmap, width: Int, radius: Float): Bitmap {
        val safeWidth = width.coerceAtLeast(1)
        val height = if (source.width > 0) (source.height * safeWidth / source.width).coerceAtLeast(1) else safeWidth
        val scaled = Bitmap.createScaledBitmap(source, safeWidth, height, true)
        val result = Bitmap.createBitmap(safeWidth, height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        val r = safeWidth * radius
        Canvas(result).drawRoundRect(RectF(0f, 0f, safeWidth.toFloat(), height.toFloat()), r, r, paint)
        if (scaled !== source) scaled.recycle()
        return result
    }

    private fun buildNotification(info: PlaybackInfo): Notification =
        if (usePlayerLayout) buildPlayerLayoutNotification(info) else buildMediaStyleNotification(info)

    /**
     * Huawei/Honor show a MediaStyle notification as a plain one whose buttons appear only
     * after expanding it, so there the player is drawn with our own layouts instead.
     */
    private fun buildPlayerLayoutNotification(info: PlaybackInfo): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(this, R.color.power_on))
            .setContentTitle(title(info))
            .setContentText(artist(info))
            .setCustomContentView(playerViews(R.layout.notification_player, info, artworkSmall))
            .setCustomBigContentView(playerViews(R.layout.notification_player_big, info, artworkBig))
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setContentIntent(openAppIntent())
            .setDeleteIntent(serviceIntent(ACTION_DISMISS))
            .setOngoing(info.playing)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun playerViews(layout: Int, info: PlaybackInfo, art: Bitmap?): RemoteViews =
        RemoteViews(packageName, layout).apply {
            setTextViewText(R.id.title, title(info))
            setTextViewText(R.id.artist, artist(info))
            if (art != null) setImageViewBitmap(R.id.art, art) else setImageViewResource(R.id.art, R.mipmap.ic_launcher)

            setImageViewResource(R.id.playPause, if (info.playing) R.drawable.ic_pause else R.drawable.ic_play)
            setContentDescription(
                R.id.playPause,
                getString(if (info.playing) R.string.action_pause else R.string.action_play),
            )
            setOnClickPendingIntent(R.id.playPause, serviceIntent(if (info.playing) ACTION_PAUSE else ACTION_PLAY))
            setOnClickPendingIntent(R.id.previous, serviceIntent(ACTION_PREVIOUS))
            setOnClickPendingIntent(R.id.next, serviceIntent(ACTION_NEXT))
            if (layout == R.layout.notification_player_big) {
                setOnClickPendingIntent(R.id.close, serviceIntent(ACTION_CLOSE))
            }

            // The button icons are white; recolour them to match the notification background.
            val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val tint = if (night) Color.WHITE else BUTTON_COLOR_LIGHT
            val buttons = listOf(R.id.previous, R.id.playPause, R.id.next)
            val all = if (layout == R.layout.notification_player_big) buttons + R.id.close else buttons
            for (id in all) setInt(id, "setColorFilter", tint)
        }

    private fun buildMediaStyleNotification(info: PlaybackInfo): Notification {
        val playPause = if (info.playing) {
            NotificationCompat.Action(R.drawable.ic_pause, getString(R.string.action_pause), serviceIntent(ACTION_PAUSE))
        } else {
            NotificationCompat.Action(R.drawable.ic_play, getString(R.string.action_play), serviceIntent(ACTION_PLAY))
        }
        val previous = NotificationCompat.Action(
            R.drawable.ic_skip_previous,
            getString(R.string.action_previous),
            serviceIntent(ACTION_PREVIOUS),
        )
        val next = NotificationCompat.Action(R.drawable.ic_skip_next, getString(R.string.action_next), serviceIntent(ACTION_NEXT))
        val close = NotificationCompat.Action(R.drawable.ic_close, getString(R.string.action_close), serviceIntent(ACTION_CLOSE))

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(this, R.color.power_on))
            .setLargeIcon(artwork)
            .setContentTitle(title(info))
            .setContentText(artist(info))
            .setContentIntent(openAppIntent())
            .setDeleteIntent(serviceIntent(ACTION_DISMISS))
            .setOngoing(info.playing)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(previous)
            .addAction(playPause)
            .addAction(next)
            .addAction(close)
            .setStyle(
                MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
            .build()
    }

    private fun title(info: PlaybackInfo): String =
        info.videoId?.let { tracks.get(it)?.title }
            ?: info.title?.takeUnless { it == "YouTube" }
            ?: getString(R.string.notif_title_default)

    private fun artist(info: PlaybackInfo): String =
        info.videoId?.let { tracks.get(it)?.artist } ?: info.artist ?: "YouTube"

    private fun serviceIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this,
            action.hashCode(),
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        // The old channel was "low importance", which Huawei folds into a collapsed group.
        manager.deleteNotificationChannel(OLD_CHANNEL_ID)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    private data class Track(val title: String?, val artist: String?)
    private data class ArtworkBundle(val full: Bitmap, val small: Bitmap, val big: Bitmap?)
    private data class MetadataKey(
        val title: String,
        val artist: String,
        val durationMs: Long,
        val artworkKey: String?,
        val hasArt: Boolean,
    )
    private data class NotificationKey(
        val title: String,
        val artist: String,
        val playing: Boolean,
        val artworkKey: String?,
        val hasArt: Boolean,
        val night: Boolean,
    )

    companion object {
        private const val OLD_CHANNEL_ID = "playback"
        private const val CHANNEL_ID = "player"
        private const val NOTIFICATION_ID = 1
        private const val BROWSER_ROOT = "root"
        private const val WAKE_LOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L
        private const val LOCK_STALE_TIMEOUT_MS = 5 * 60 * 1000L
        private const val MAX_CACHED_TRACKS = 200
        private const val MAX_CACHED_ARTWORK = 8
        private const val FOCUS_GUARD_MS = 2000L
        private const val NETWORK_TIMEOUT_MS = 6_000
        private const val MAX_ARTWORK_WIDTH = 480
        private const val SMALL_ARTWORK_WIDTH = 192
        private const val BIG_ARTWORK_WIDTH = 400
        private const val BUTTON_COLOR_LIGHT = 0xFF1F1F1F.toInt()
        private val ARTWORK_HOSTS = setOf("ytimg.com", "ggpht.com", "googleusercontent.com")

        private fun isAllowedArtworkUrl(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || '\\' in trimmed) return false
            val parsed = try {
                URL(trimmed)
            } catch (_: Exception) {
                return false
            }
            if (!parsed.protocol.equals("https", ignoreCase = true)) return false
            if (!parsed.userInfo.isNullOrEmpty()) return false
            if (parsed.port != -1 && parsed.port != 443) return false
            val host = parsed.host.lowercase(Locale.ROOT)
            return ARTWORK_HOSTS.any { host == it || host.endsWith(".$it") }
        }

        /** Huawei and Honor need the custom player layouts, see [buildPlayerLayoutNotification]. */
        private val usePlayerLayout = Build.MANUFACTURER.lowercase() in setOf("huawei", "honor")

        private const val ACTION_SHOW = "com.ytbg.app.SHOW"
        const val ACTION_PLAY = "com.ytbg.app.PLAY"
        const val ACTION_PAUSE = "com.ytbg.app.PAUSE"
        const val ACTION_NEXT = "com.ytbg.app.NEXT"
        const val ACTION_PREVIOUS = "com.ytbg.app.PREVIOUS"
        private const val ACTION_CLOSE = "com.ytbg.app.CLOSE"
        private const val ACTION_DISMISS = "com.ytbg.app.DISMISS"

        /** True while the player notification is up (the service may also run just bound). */
        @Volatile
        var isShowing = false
            private set

        /** Set once the WebView turns out to manage audio focus itself; lasts for the process. */
        private var focusConflict = false

        /** Shows the player. Only allowed while the app is in the foreground. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, PlaybackService::class.java).setAction(ACTION_SHOW),
                )
            } catch (e: IllegalStateException) {
                // Started from the background on Android 12+: retried when the app is visible again.
                Diagnostics.note(context, context.getString(R.string.diag_fgs_blocked))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PlaybackService::class.java))
        }
    }
}

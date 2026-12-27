package com.ytbg.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Checks GitHub Releases for newer builds of YT Background, downloads the signed APK into
 * app cache with progress reporting, and hands it to Android's package installer via FileProvider.
 */
object AppUpdater {

    const val CURRENT_BUILD: Int = BuildConfig.BUILD_NUMBER

    private const val RELEASES_API = "https://api.github.com/repos/MulphanN1/YT-lock-screen-/releases/latest"
    private const val FALLBACK_APK_URL = "https://github.com/MulphanN1/YT-lock-screen-/releases/latest/download/YT-Fon.apk"
    private const val APK_ASSET_NAME = "YT-Fon.apk"
    private const val SHA256SUMS_ASSET_NAME = "SHA256SUMS.txt"
    private const val UPDATES_DIR = "updates"

    private const val CHECK_INTERVAL_MS = 12 * 60 * 60 * 1000L
    private const val API_TIMEOUT_MS = 8_000
    private const val DOWNLOAD_TIMEOUT_MS = 15_000
    private const val MAX_REDIRECTS = 5
    private const val MIN_APK_BYTES = 100_000L
    private const val MAX_CHECKSUM_BYTES = 16_384
    private const val BYTES_PER_MB = 1024.0 * 1024.0

    private val BUILD_TAG_REGEX = Regex("build-(\\d+)")
    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val ALLOWED_UPDATE_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val downloading = AtomicBoolean(false)

    data class Release(
        val buildNumber: Int,
        val tag: String,
        val title: String,
        val notes: String?,
        val apkUrl: String,
        val sizeBytes: Long,
        val sha256SumsUrl: String? = null,
    )

    sealed class CheckResult {
        data class Available(val release: Release) : CheckResult()
        object UpToDate : CheckResult()
        object Failed : CheckResult()
    }

    /** Deletes leftover APK files from cache once the app launches. */
    fun cleanupOldDownloads(context: Context) {
        if (downloading.get()) return
        val app = context.applicationContext
        executor.execute {
            if (downloading.get()) return@execute
            File(app.cacheDir, UPDATES_DIR).listFiles()?.forEach { file ->
                if (file.isFile) file.delete()
            }
        }
    }

    /** Quietly checks for a newer release at most once every 12 hours; skips dismissed builds. */
    fun checkIfDue(context: Context, onAvailable: (Release) -> Unit) {
        val now = System.currentTimeMillis()
        if (now - Prefs.lastUpdateCheckAt(context) < CHECK_INTERVAL_MS) return
        val app = context.applicationContext
        executor.execute {
            val release = fetchLatestRelease() ?: return@execute
            Prefs.setLastUpdateCheckAt(app, System.currentTimeMillis())
            Prefs.setLatestKnownBuild(app, release.buildNumber)
            if (release.buildNumber <= CURRENT_BUILD) return@execute
            if (release.buildNumber == Prefs.dismissedUpdateBuild(app)) return@execute
            main.post { onAvailable(release) }
        }
    }

    /** Explicit user-initiated check from Settings (bypasses throttle and skip state). */
    fun checkNow(context: Context, callback: (CheckResult) -> Unit) {
        val app = context.applicationContext
        executor.execute {
            val release = fetchLatestRelease()
            val result = when {
                release == null -> CheckResult.Failed
                else -> {
                    Prefs.setLastUpdateCheckAt(app, System.currentTimeMillis())
                    Prefs.setLatestKnownBuild(app, release.buildNumber)
                    if (release.buildNumber > CURRENT_BUILD) {
                        CheckResult.Available(release)
                    } else {
                        CheckResult.UpToDate
                    }
                }
            }
            main.post { callback(result) }
        }
    }

    fun showUpdateDialog(
        activity: AppCompatActivity,
        release: Release,
        allowSkip: Boolean,
        onNeedInstallPermission: (File) -> Unit,
    ) {
        if (activity.isDestroyed || activity.isFinishing) return
        val parts = mutableListOf<String>()
        if (release.sizeBytes > 0L) {
            parts.add(activity.getString(R.string.update_size, release.sizeBytes / BYTES_PER_MB))
        }
        release.notes?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        parts.add(activity.getString(R.string.update_install_note))

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_available_title, release.buildNumber))
            .setMessage(parts.joinToString("\n\n"))
            .setPositiveButton(R.string.update_action_now) { _, _ ->
                startDownloadAndInstall(activity, release, onNeedInstallPermission)
            }
            .setNegativeButton(R.string.update_action_later, null)
        if (allowSkip) {
            builder.setNeutralButton(R.string.update_action_skip) { _, _ ->
                Prefs.setDismissedUpdateBuild(activity, release.buildNumber)
            }
        }
        builder.show()
    }

    private fun startDownloadAndInstall(
        activity: AppCompatActivity,
        release: Release,
        onNeedInstallPermission: (File) -> Unit,
    ) {
        if (activity.isDestroyed || activity.isFinishing) return
        if (!downloading.compareAndSet(false, true)) return

        val dp = { value: Int ->
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                activity.resources.displayMetrics,
            ).toInt()
        }
        val statusView = TextView(activity).apply {
            text = activity.getString(R.string.update_downloading_start)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
            addView(statusView)
            addView(
                progressBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12) },
            )
        }

        val cancelled = AtomicBoolean(false)
        val dialog: AlertDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.update_downloading_title)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                cancelled.set(true)
            }
            .show()

        val activityRef = WeakReference(activity)
        val dialogRef = WeakReference(dialog)
        val statusRef = WeakReference(statusView)
        val progressRef = WeakReference(progressBar)
        val app = activity.applicationContext
        executor.execute {
            val file = try {
                downloadApk(app, release, cancelled) { downloaded, total ->
                    main.post {
                        val act = activityRef.get()
                        val dlg = dialogRef.get()
                        val status = statusRef.get()
                        val bar = progressRef.get()
                        if (act == null || act.isFinishing || act.isDestroyed ||
                            dlg == null || !dlg.isShowing || cancelled.get()
                        ) {
                            return@post
                        }
                        val downloadedMb = downloaded / BYTES_PER_MB
                        if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            bar?.isIndeterminate = false
                            bar?.progress = pct
                            status?.text = act.getString(
                                R.string.update_downloading_progress,
                                pct,
                                downloadedMb,
                                total / BYTES_PER_MB,
                            )
                        } else {
                            status?.text = act.getString(R.string.update_downloading_bytes, downloadedMb)
                        }
                    }
                }
            } finally {
                downloading.set(false)
            }

            main.post {
                val act = activityRef.get()
                val dlg = dialogRef.get()
                safeDismiss(act, dlg)
                if (cancelled.get() || act == null || act.isDestroyed || act.isFinishing) return@post
                if (file == null) {
                    Toast.makeText(act, R.string.update_download_failed, Toast.LENGTH_LONG).show()
                } else {
                    installApk(act, file, onNeedInstallPermission)
                }
            }
        }
    }

    /** Launches the Android package installer for [apkFile], requesting permission on Android 8+ first. */
    fun installApk(
        activity: AppCompatActivity,
        apkFile: File,
        onNeedInstallPermission: (File) -> Unit,
    ) {
        if (activity.isDestroyed || activity.isFinishing || !apkFile.exists()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.update_permission_title)
                .setMessage(R.string.update_permission_message)
                .setPositiveButton(R.string.update_permission_open) { _, _ ->
                    onNeedInstallPermission(apkFile)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.update_install_error, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(activity, R.string.update_install_error, Toast.LENGTH_LONG).show()
        }
    }

    /** Builds the system settings intent that lets the user allow APK installs from this app. */
    fun unknownSourcesIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }

    private fun fetchLatestRelease(): Release? {
        var connection: HttpURLConnection? = null
        return try {
            connection = openWithRedirects(
                RELEASES_API,
                timeoutMs = API_TIMEOUT_MS,
                accept = "application/vnd.github+json",
            ) ?: return null
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
            val tag = json.optString("tag_name").ifBlank { return null }
            val buildNumber = BUILD_TAG_REGEX.find(tag)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
            val title = json.optString("name").ifBlank { tag }
            val notes = cleanNotes(json.optString("body"))

            var apkUrl = FALLBACK_APK_URL
            var sizeBytes = 0L
            var sha256SumsUrl: String? = null
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    when (asset.optString("name")) {
                        APK_ASSET_NAME -> {
                            val candidate = asset.optString("browser_download_url").ifBlank { FALLBACK_APK_URL }
                            if (!isAllowedUpdateUrlString(candidate)) return null
                            apkUrl = candidate
                            sizeBytes = asset.optLong("size", 0L)
                        }
                        SHA256SUMS_ASSET_NAME -> {
                            val candidate = asset.optString("browser_download_url").ifBlank { null }
                            if (candidate != null) {
                                if (!isAllowedUpdateUrlString(candidate)) return null
                                sha256SumsUrl = candidate
                            }
                        }
                    }
                }
            }
            Release(buildNumber, tag, title, notes, apkUrl, sizeBytes, sha256SumsUrl)
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun downloadApk(
        context: Context,
        release: Release,
        cancelled: AtomicBoolean,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File? {
        val dir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
        val target = File(dir, "YT-Fon-build-${release.buildNumber}.apk")
        val temp = File(dir, "YT-Fon-build-${release.buildNumber}.apk.tmp")
        temp.delete()

        // Fail closed when the release publishes SHA256SUMS.txt.
        val expectedSha256 = if (release.sha256SumsUrl != null) {
            if (cancelled.get()) return null
            fetchExpectedSha256(release.sha256SumsUrl, APK_ASSET_NAME) ?: return null
        } else {
            null
        }

        var connection: HttpURLConnection? = null
        return try {
            connection = openWithRedirects(release.apkUrl) ?: return null
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val contentLength = connection.contentLengthLong.takeIf { it > 0L } ?: release.sizeBytes
            var downloaded = 0L
            var lastReportedAt = 0L
            val buffer = ByteArray(16 * 1024)
            connection.inputStream.use { input ->
                FileOutputStream(temp).use { output ->
                    while (true) {
                        if (cancelled.get()) return null
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportedAt >= 120L || (contentLength > 0L && downloaded >= contentLength)) {
                            lastReportedAt = now
                            onProgress(downloaded, contentLength)
                        }
                    }
                }
            }
            if (cancelled.get() || !isValidApk(temp)) {
                temp.delete()
                return null
            }
            if (expectedSha256 != null && !verifySha256(temp, expectedSha256)) {
                temp.delete()
                return null
            }
            target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            target
        } catch (e: Exception) {
            temp.delete()
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun safeDismiss(activity: AppCompatActivity?, dialog: AlertDialog?) {
        if (activity == null || activity.isFinishing || activity.isDestroyed || dialog == null) return
        try {
            if (dialog.isShowing) dialog.dismiss()
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun isAllowedUpdateUrlString(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || '\\' in trimmed) return false
        val parsed = try {
            URL(trimmed)
        } catch (_: Exception) {
            return false
        }
        return isAllowedUpdateUrl(parsed)
    }

    private fun isAllowedUpdateUrl(url: URL): Boolean {
        if (!url.protocol.equals("https", ignoreCase = true)) return false
        if (!url.userInfo.isNullOrEmpty()) return false
        if (url.port != -1 && url.port != 443) return false
        val host = url.host.lowercase(Locale.ROOT)
        return host in ALLOWED_UPDATE_HOSTS
    }

    private fun openWithRedirects(
        startUrl: String,
        timeoutMs: Int = DOWNLOAD_TIMEOUT_MS,
        accept: String? = null,
    ): HttpURLConnection? {
        if (!isAllowedUpdateUrlString(startUrl)) return null
        var current = URL(startUrl.trim())
        for (attempt in 0..MAX_REDIRECTS) {
            if (!isAllowedUpdateUrl(current)) return null
            val connection = (current.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "YT-Fon/${BuildConfig.VERSION_NAME}")
                if (accept != null) setRequestProperty("Accept", accept)
            }
            val code = connection.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (attempt == MAX_REDIRECTS || location.isNullOrBlank() || '\\' in location) return null
                val next = try {
                    URL(current, location.trim())
                } catch (_: Exception) {
                    return null
                }
                if (!isAllowedUpdateUrl(next)) return null
                current = next
            } else {
                return connection
            }
        }
        return null
    }

    private fun fetchExpectedSha256(sumsUrl: String, assetName: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = openWithRedirects(sumsUrl, timeoutMs = API_TIMEOUT_MS) ?: return null
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            var total = 0
            connection.inputStream.use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > MAX_CHECKSUM_BYTES) return null
                    out.write(buf, 0, read)
                }
            }
            parseSha256ForAsset(out.toString(Charsets.UTF_8.name()), assetName)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseSha256ForAsset(sumsText: String, assetName: String): String? {
        var matched: String? = null
        for (line in sumsText.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val hash = parts[0].lowercase(Locale.ROOT)
            if (!SHA256_HEX_REGEX.matches(hash)) continue
            val fileToken = parts[1].removePrefix("*").removePrefix("./").trim()
            if (fileToken == assetName || fileToken.substringAfterLast('/') == assetName) {
                if (matched != null && matched != hash) return null
                matched = hash
            }
        }
        return matched
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun verifySha256(file: File, expectedHex: String): Boolean {
        if (!file.exists() || !SHA256_HEX_REGEX.matches(expectedHex)) return false
        val actual = sha256Hex(file).toByteArray(Charsets.US_ASCII)
        val expected = expectedHex.lowercase(Locale.ROOT).toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(actual, expected)
    }

    private fun isValidApk(file: File): Boolean {
        if (!file.exists() || file.length() < MIN_APK_BYTES) return false
        val magic = ByteArray(2)
        val read = FileInputStream(file).use { it.read(magic) }
        return read == 2 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte()
    }

    private fun cleanNotes(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("**Full Changelog**") }
            .map { line ->
                line.removePrefix("## ")
                    .removePrefix("### ")
                    .replace(Regex("\\s+by @\\S+ in https?://\\S+"), "")
                    .replace("**", "")
            }
            .take(6)
            .joinToString("\n")
            .trim()
        if (cleaned.isEmpty()) return null
        return if (cleaned.length > 420) cleaned.take(417) + "…" else cleaned
    }
}

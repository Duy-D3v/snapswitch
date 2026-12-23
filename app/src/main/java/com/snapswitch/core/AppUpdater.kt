package com.snapswitch.core

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Zero-dependency, on-demand in-app updater backed by GitHub Releases.
 *
 * Security & lightness:
 * - Zero background polling or persistent threads.
 * - Enforces HTTPS + trusted GitHub hosts on every redirect hop.
 * - Verifies ZIP/APK magic bytes (PK\x03\x04) and minimum size before installing.
 * - Installs directly in-place via FileProvider (seamless with permanent signing key).
 */
object AppUpdater {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/Duy-D3v/snapswitch/releases/latest"
    private const val EXPECTED_REPO_PATH_PREFIX = "/Duy-D3v/snapswitch/"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val MAX_REDIRECTS = 5
    private const val MIN_APK_SIZE_BYTES = 50_000L
    private const val STALE_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    private const val UPDATES_SUBDIR = "updates"
    private const val APK_FILENAME = "SnapSwitch-update.apk"

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val assetName: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val releaseNotes: String
    )

    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val remoteParts = parseVersionParts(remoteVersion) ?: return false
        val currentParts = parseVersionParts(currentVersion) ?: return false
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }

    fun isTrustedDownloadUrl(url: String): Boolean {
        return try {
            val uri = URI(url.trim())
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase() ?: return false
            val path = uri.rawPath.orEmpty()
            when {
                host == "github.com" -> path.startsWith(EXPECTED_REPO_PATH_PREFIX)
                host.endsWith(".githubusercontent.com") -> true
                else -> false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun parseReleaseJson(jsonText: String): ReleaseInfo? {
        if (jsonText.isBlank()) return null
        return try {
            val root = JSONObject(jsonText)
            val tagName = root.optString("tag_name", "").trim()
            if (tagName.isBlank()) return null
            val versionName = tagName.removePrefix("v").removePrefix("V").trim()
            if (parseVersionParts(versionName) == null) return null
            val body = root.optString("body", "").trim()
            val assets = root.optJSONArray("assets") ?: return null

            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                val downloadUrl = asset.optString("browser_download_url", "").trim()
                val size = asset.optLong("size", 0L)
                if (name.endsWith(".apk", ignoreCase = true) && isTrustedDownloadUrl(downloadUrl)) {
                    return ReleaseInfo(
                        tagName = tagName,
                        versionName = versionName,
                        assetName = name,
                        downloadUrl = downloadUrl,
                        sizeBytes = size,
                        releaseNotes = body
                    )
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun fetchLatestRelease(): Result<ReleaseInfo> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "SnapSwitch-Android")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result.failure(IllegalStateException("GitHub HTTP $code"))
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val info = parseReleaseJson(body)
                ?: return Result.failure(IllegalStateException("No valid APK asset found in latest release"))
            Result.success(info)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (Int) -> Unit
    ): Result<File> {
        if (!isTrustedDownloadUrl(release.downloadUrl)) {
            return Result.failure(SecurityException("Untrusted download URL"))
        }

        val updatesDir = File(context.cacheDir, UPDATES_SUBDIR).apply { mkdirs() }
        val tmpFile = File(updatesDir, "$APK_FILENAME.tmp")
        val finalFile = File(updatesDir, APK_FILENAME)
        if (tmpFile.exists()) tmpFile.delete()

        var conn: HttpURLConnection? = null
        return try {
            conn = openTrustedFollowingRedirects(release.downloadUrl)
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.sizeBytes
            var downloaded = 0L
            var lastReportedPct = -1

            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (tmpFile.length() < MIN_APK_SIZE_BYTES || !hasApkZipMagic(tmpFile)) {
                tmpFile.delete()
                return Result.failure(IllegalStateException("Downloaded file is not a valid APK"))
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            Result.success(finalFile)
        } catch (t: Throwable) {
            try {
                tmpFile.delete()
            } catch (_: Throwable) {
            }
            Result.failure(t)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun cleanupStaleApks(context: Context) {
        try {
            val dir = File(context.cacheDir, UPDATES_SUBDIR)
            if (!dir.isDirectory) return
            val cutoff = System.currentTimeMillis() - STALE_MAX_AGE_MS
            dir.listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(".tmp") || file.lastModified() < cutoff)) {
                    file.delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun openTrustedFollowingRedirects(startUrl: String): HttpURLConnection {
        var currentUrl = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!isTrustedDownloadUrl(currentUrl)) {
                throw SecurityException("Untrusted redirect URL")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 20_000
                setRequestProperty("User-Agent", "SnapSwitch-Android")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                if (location.isBlank()) throw IllegalStateException("Redirect missing Location header")
                currentUrl = URI(currentUrl).resolve(location).toString()
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("Download HTTP $code")
            }
            return conn
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun hasApkZipMagic(file: File): Boolean {
        return try {
            file.inputStream().use { input ->
                val magic = ByteArray(4)
                val read = input.read(magic)
                read == 4 &&
                    magic[0] == 0x50.toByte() && // P
                    magic[1] == 0x4B.toByte() && // K
                    magic[2] == 0x03.toByte() &&
                    magic[3] == 0x04.toByte()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun parseVersionParts(raw: String): List<Int>? {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').trim()
        if (cleaned.isEmpty()) return null
        val segments = cleaned.split('.')
        val out = ArrayList<Int>(segments.size)
        for (seg in segments) {
            val num = seg.toIntOrNull() ?: return null
            if (num < 0) return null
            out.add(num)
        }
        return out.ifEmpty { null }
    }
}

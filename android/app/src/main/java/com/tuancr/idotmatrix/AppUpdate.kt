package com.tuancr.idotmatrix

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * In-app self-update against the project's GitHub releases (same idea as the
 * Reframe app's /app/version.json matcher, but with no server of our own).
 *
 * The latest public release is looked up anonymously. When the release carries
 * a `version.json` asset (written by the Android workflow) its numeric
 * `versionCode`, sha256 and notes are used; otherwise the release tag is
 * compared with the installed version name.
 *
 * Everything here blocks network/disk — call it from a background thread.
 */
object AppUpdate {

    private const val API_URL =
        "https://api.github.com/repos/tuan-cre/idotmatrix-api-client/releases/latest"
    private const val USER_AGENT = "iDotMatrix-Studio-Android"
    private const val TIMEOUT_MS = 15000
    private const val MAX_APK_BYTES = 200L * 1024 * 1024

    data class Info(
        val versionCode: Long,
        val versionName: String,
        val apkName: String,
        val apkUrl: String,
        val sha256: String?,
        val size: Long,
        val notes: String?,
    )

    class UpdateException(message: String) : Exception(message)

    /**
     * Returns the available release when it is newer than the installed one,
     * or null when the app is up to date.
     */
    fun check(currentVersionCode: Long, currentVersionName: String): Info? {
        val release = fetchJson(API_URL)
            ?: throw UpdateException("could not reach GitHub")
        if (release.optBoolean("draft", false) || release.optBoolean("prerelease", false)) return null

        val tag = release.optString("tag_name", "").removePrefix("v")
        val assets = release.optJSONArray("assets")
            ?: throw UpdateException("the release has no files")

        var manifestUrl: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            if (asset.optString("name") == "version.json") {
                manifestUrl = asset.optString("browser_download_url")
                break
            }
        }
        val manifest: JSONObject? = if (manifestUrl.isNullOrBlank()) null else runCatching {
            fetchJson(manifestUrl!!, accept = "application/json")
        }.getOrNull()

        val remoteCode = manifest?.optLong("versionCode", 0L) ?: 0L
        val remoteName = manifest?.optString("versionName", "")
            ?.takeIf { it.isNotBlank() }
            ?: tag
        val newer = if (remoteCode > 0L) {
            remoteCode > currentVersionCode
        } else {
            versionGreater(remoteName, currentVersionName)
        }
        if (!newer) return null

        val wantedName = manifest?.optString("apk", "").orEmpty()
        var url: String? = null
        var size = 0L
        var name = ""
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val assetName = asset.optString("name")
            if (!assetName.endsWith(".apk", ignoreCase = true)) continue
            if (wantedName.isNotEmpty() && assetName != wantedName) continue
            url = asset.optString("browser_download_url")
            size = asset.optLong("size", 0L)
            name = assetName
            break
        }
        if (url.isNullOrBlank()) {
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val assetName = asset.optString("name")
                if (!assetName.endsWith(".apk", ignoreCase = true)) continue
                url = asset.optString("browser_download_url")
                size = asset.optLong("size", 0L)
                name = assetName
                break
            }
        }
        if (url.isNullOrBlank()) return null
        if (!url.startsWith("https://")) throw UpdateException("the update link is not HTTPS")

        return Info(
            versionCode = remoteCode,
            versionName = remoteName,
            apkName = name.ifBlank { "idotmatrix-android-$remoteName.apk" },
            apkUrl = url,
            sha256 = manifest?.optString("sha256")?.takeIf { it.isNotBlank() },
            size = size,
            notes = manifest?.optString("notes")?.takeIf { it.isNotBlank() },
        )
    }

    private fun fetchJson(url: String, accept: String = "application/vnd.github+json"): JSONObject? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", USER_AGENT)
            instanceFollowRedirects = true
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw UpdateException("GitHub answered HTTP $code")
            }
            val body = connection.inputStream.use { readLimited(it, 2 * 1024 * 1024) }
            return JSONObject(String(body, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Download [url] to [dest] (via a temp file) and return the SHA-256 hex of
     * the file. [onProgress] receives 0..100, or -1 when the length is unknown.
     */
    fun download(url: String, dest: File, onProgress: (Int) -> Unit): String {
        if (!url.startsWith("https://")) throw UpdateException("the update link is not HTTPS")
        val dir = dest.parentFile ?: throw UpdateException("no update directory")
        if (!dir.exists() && !dir.mkdirs()) throw UpdateException("cannot create the update directory")
        val temp = File(dir, dest.name + ".part")
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = 60000
            setRequestProperty("User-Agent", USER_AGENT)
            instanceFollowRedirects = true
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw UpdateException("download answered HTTP $code")
            }
            val total = connection.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            connection.inputStream.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var lastPct = -2
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        count += n
                        if (count > MAX_APK_BYTES) throw UpdateException("the update is larger than 200 MB")
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                        val pct = if (total > 0) (count * 100 / total).toInt() else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
            }
            if (temp.length() <= 0L) throw UpdateException("the download was empty")
            if (dest.exists()) dest.delete()
            if (!temp.renameTo(dest)) {
                temp.copyTo(dest, overwrite = true)
                temp.delete()
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            temp.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > max) throw UpdateException("the response is too large")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Compare dotted version names by number; a suffix like the `b` in `0.7.5b` is ignored. */
    fun versionGreater(remote: String, current: String): Boolean {
        fun parts(v: String): List<Int> =
            v.trim().removePrefix("v").split(".", "-").map { part ->
                part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            }
        val a = parts(remote)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}

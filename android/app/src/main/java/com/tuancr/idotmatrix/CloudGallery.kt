package com.tuancr.idotmatrix

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The vendor cloud gallery of the official app, ported from
 * `idotmatrix/util/cloud_gallery.py`. The server is not ours: requests are signed
 * (MD5 over the sorted, URL-encoded parameters including the app key), the body is
 * AES-256-CBC encrypted and Base64 encoded, and requests are spaced at least one
 * second apart. Downloads come back weirdly encoded (Base64 written backwards,
 * URL encoded, 32 characters of padding on each side) unless they already are a
 * picture. Everything here blocks — call it from the BLE IO thread.
 */
object CloudGallery {

    class CloudException(message: String) : Exception(message)

    private const val API_URL = "https://manage.heaton.com.cn/api/rm/getMaterialUnderCategory"
    private const val USER_AGENT = "okhttp/4.12.0"
    private const val KEY = "Jy47rzJAgKMfrcc92PamyyukQqB7wmFu"
    private const val IV = "0000000000000000"
    private const val PAGE_SIZE = 20
    private const val MIN_REQUEST_INTERVAL_MS = 1000L
    private const val TIMEOUT_MS = 30000
    private const val MAX_DOWNLOAD_BYTES = 20 * 1024 * 1024

    /** (name the server knows, name to show in the app) */
    val CATEGORIES: List<Pair<String, String>> = listOf(
        "日常" to "Daily",
        "节日" to "Holidays",
        "表情" to "Emoji",
        "创意" to "Creative",
        "商业" to "Business",
    )

    private val LIST_SIZES: Set<Pair<Int, Int>> = setOf(16 to 16, 32 to 32, 64 to 64, 32 to 8, 64 to 16)
    private const val GENERIC_CATEGORY = "iDotMatrix"

    private val requestLock = Any()
    private var lastRequestMs = 0L

    data class Item(
        val fileId: Long,
        val url: String,
        val format: String,
        val width: Int,
        val height: Int,
        val category: String,
        val uploaded: String,
    )

    data class Page(val items: List<Item>, val page: Int, val totalPages: Int, val totalCount: Int)

    fun categoryName(category: String, width: Int, height: Int): String =
        if ((width to height) in LIST_SIZES) "${category}_IDM" else GENERIC_CATEGORY

    private fun waitForTurn() {
        synchronized(requestLock) {
            val now = System.currentTimeMillis()
            val waitMs = MIN_REQUEST_INTERVAL_MS - (now - lastRequestMs)
            if (lastRequestMs > 0 && waitMs > 0) {
                Thread.sleep(waitMs)
            }
            lastRequestMs = System.currentTimeMillis()
        }
    }

    // --- signing / encryption (mirrors the Python helpers) ---

    /** Java-URLEncoder-compatible encoding, but `&`, `=` and `?` stay as they are. */
    private fun urlEncode(text: String): String {
        val sb = StringBuilder()
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            val b = byte.toInt() and 0xFF
            val ch = b.toChar()
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                    ch == '-' || ch == '_' || ch == '.' || ch == '~' ||
                    ch == '&' || ch == '=' || ch == '?' -> sb.append(ch)
                b == 0x20 -> sb.append('+')
                else -> sb.append('%').append(String.format("%02X", b))
            }
        }
        return sb.toString()
    }

    private fun queryString(params: Map<String, String>): String =
        params.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }

    private fun aesCrypt(data: ByteArray, encrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val keySpec = SecretKeySpec(KEY.toByteArray(Charsets.UTF_8), "AES")
        val ivSpec = IvParameterSpec(IV.toByteArray(Charsets.US_ASCII))
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, keySpec, ivSpec)
        return cipher.doFinal(data)
    }

    private fun md5Hex(data: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(data)
            .joinToString("") { String.format("%02x", it.toInt() and 0xFF) }

    private fun buildRequest(params: Map<String, String>, timestamp: String, nonce: String): Pair<String, ByteArray> {
        val signed = params + mapOf("random" to nonce, "timestamp" to timestamp, "app_key" to KEY)
        val sign = md5Hex(urlEncode(queryString(signed)).toByteArray(Charsets.UTF_8))
        val bodyText = Base64.encodeToString(
            aesCrypt(urlEncode(queryString(params)).toByteArray(Charsets.UTF_8), encrypt = true),
            Base64.NO_WRAP,
        )
        return "$API_URL?sign=$sign&timestamp=$timestamp&random=$nonce" to bodyText.toByteArray(Charsets.US_ASCII)
    }

    private fun parseResponse(raw: ByteArray): JSONObject {
        val decrypted: ByteArray
        try {
            decrypted = aesCrypt(Base64.decode(raw, Base64.DEFAULT), encrypt = false)
        } catch (e: Exception) {
            throw CloudException("the answer of the server is not readable: ${e.message}")
        }
        val answer = try {
            JSONObject(String(decrypted, Charsets.UTF_8))
        } catch (e: Exception) {
            throw CloudException("the answer of the server is not readable: ${e.message}")
        }
        if (answer.optInt("status", -1) != 0) {
            throw CloudException("the server says: ${answer.optString("msg", answer.opt("status").toString())}")
        }
        return answer.getJSONObject("data")
    }

    // --- API ---

    fun listItems(category: String, width: Int, height: Int, page: Int = 1, count: Int = PAGE_SIZE): Page {
        val params = mapOf(
            "appid" to "140",
            "sort" to "1",
            "page" to page.toString(),
            "count" to count.toString(),
            "category_name" to categoryName(category, width, height),
            "type" to "动画",
            "label" to "ALL,",
            "width" to width.toString(),
            "height" to height.toString(),
            "filter_tags" to "IDM_",
            "file_lang" to "none,en",
        )
        val nonceChars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val random = SecureRandom()
        val nonce = buildString { repeat(8) { append(nonceChars[random.nextInt(nonceChars.length)]) } }
        val timestamp = (System.currentTimeMillis() / 1000).toString()
        val (url, body) = buildRequest(params, timestamp, nonce)

        waitForTurn()
        val data: JSONObject = try {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                connection.outputStream.use { it.write(body) }
                val code = connection.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    throw CloudException("the server answered HTTP $code")
                }
                parseResponse(connection.inputStream.use { readLimited(it, 5 * 1024 * 1024) })
            } finally {
                connection.disconnect()
            }
        } catch (e: CloudException) {
            throw e
        } catch (e: Exception) {
            throw CloudException("could not reach the server: ${e.message}")
        }

        val records = data.optJSONArray("records")
        val items = mutableListOf<Item>()
        if (records != null) {
            for (i in 0 until records.length()) {
                val record = records.getJSONObject(i)
                val filePath = record.optString("file_path", "")
                if (!record.has("file_id") || filePath.isEmpty()) continue
                val format = record.optString("format", "").ifEmpty { "gif" }
                items.add(
                    Item(
                        fileId = record.optLong("file_id"),
                        url = filePath,
                        format = format,
                        width = record.optInt("width", width),
                        height = record.optInt("height", height),
                        category = record.optString("category_name", ""),
                        uploaded = record.optString("uploadtime", ""),
                    )
                )
            }
        }
        return Page(
            items = items,
            page = data.optInt("pageNo", page),
            totalPages = data.optInt("totalPage", 1),
            totalCount = data.optInt("totalCount", items.size),
        )
    }

    fun download(item: Item): ByteArray {
        require(Regex("[A-Za-z0-9]{1,8}").matches(item.format)) { "unknown file format ${item.format}" }
        require(item.url.startsWith("https://")) { "not a download link: ${item.url}" }
        waitForTurn()
        val content: ByteArray = try {
            val connection = (URL(item.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    throw CloudException("download answered HTTP ${connection.responseCode}")
                }
                connection.inputStream.use { readLimited(it, MAX_DOWNLOAD_BYTES) }
            } finally {
                connection.disconnect()
            }
        } catch (e: CloudException) {
            throw e
        } catch (e: Exception) {
            throw CloudException("could not download cloud-${item.fileId}: ${e.message}")
        }
        if (content.isEmpty()) throw CloudException("cloud-${item.fileId} is empty")
        return decodeDownload(content)
    }

    // --- the vendor's download encoding ---

    private val imageMagic = listOf(
        byteArrayOf(0x47, 0x49, 0x46, 0x38), // GIF8
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47), // PNG
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), // JPEG
    )

    fun looksLikeImage(content: ByteArray): Boolean =
        imageMagic.any { magic -> content.size >= magic.size && magic.indices.all { content[it] == magic[it] } }

    fun decodeDownload(content: ByteArray): ByteArray {
        if (looksLikeImage(content)) return content
        try {
            val text = String(content, Charsets.US_ASCII)
            require(text.length > 64) { "too short" }
            val trimmed = text.substring(32, text.length - 32).replace("+", "-")
            val unquoted = percentDecode(trimmed)
            val reversed = unquoted.reversed()
            val normalized = reversed.filterNot { it.isWhitespace() }.replace("-", "+").replace("_", "/")
            val picture = Base64.decode(normalized, Base64.DEFAULT)
            require(looksLikeImage(picture)) { "the decoded download is not a picture" }
            return picture
        } catch (e: CloudException) {
            throw e
        } catch (e: Exception) {
            throw CloudException("the download is not a picture and cannot be decoded: ${e.message}")
        }
    }

    private fun percentDecode(text: String): String {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '%' && i + 2 < text.length + 0 && i + 2 <= text.length - 1) {
                val hex = text.substring(i + 1, i + 3)
                out.write(Integer.parseInt(hex, 16))
                i += 3
            } else {
                require(ch.code < 128) { "non-ASCII character in download" }
                out.write(ch.code)
                i++
            }
        }
        return String(out.toByteArray(), Charsets.US_ASCII)
    }

    private fun readLimited(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw CloudException("download is larger than ${maxBytes / (1024 * 1024)} MB")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}

package com.tuancr.idotmatrix

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CloudGalleryTest {

    // Values produced by the Python reference (`idotmatrix/util/cloud_gallery.py`).
    private val params = mapOf(
        "appid" to "140",
        "sort" to "1",
        "page" to "1",
        "count" to "20",
        "category_name" to "日常_IDM",
        "type" to "动画",
        "label" to "ALL,",
        "width" to "32",
        "height" to "32",
        "filter_tags" to "IDM_",
        "file_lang" to "none,en",
    )
    private val expectedUrl =
        "https://manage.heaton.com.cn/api/rm/getMaterialUnderCategory" +
            "?sign=985e9865438ccb1b92da70ff0eabd5b7&timestamp=1700000000&random=AbCd1234"
    private val expectedBodyPlain =
        "appid=140&category_name=%E6%97%A5%E5%B8%B8_IDM&count=20&file_lang=none%2Cen&filter_tags=IDM_" +
            "&height=32&label=ALL%2C&page=1&sort=1&type=%E5%8A%A8%E7%94%BB&width=32"

    @Test
    fun urlEncodeMatchesJavaUrlEncoderExceptSafeCharacters() {
        assertEquals("a+b", CloudGallery.urlEncode("a b"))
        assertEquals("a%2Cb", CloudGallery.urlEncode("a,b"))
        assertEquals("&=?_-." + "~", CloudGallery.urlEncode("&=?_-.~"))
        assertEquals("%E6%97%A5%E5%B8%B8", CloudGallery.urlEncode("日常"))
    }

    @Test
    fun queryStringIsSortedByKey() {
        assertEquals("a=1&b=two&c=3", CloudGallery.queryString(mapOf("c" to "3", "a" to "1", "b" to "two")))
    }

    @Test
    fun md5HexMatchesKnownVector() {
        assertEquals("900150983cd24fb0d6963f7d28e17f72", CloudGallery.md5Hex("abc".toByteArray()))
    }

    @Test
    fun buildRequestMatchesPythonSignatureAndBody() {
        val (url, body) = CloudGallery.buildRequest(params, "1700000000", "AbCd1234")
        assertEquals(expectedUrl, url)
        val decrypted = CloudGallery.aesCrypt(Base64.getDecoder().decode(body), encrypt = false)
        assertEquals(expectedBodyPlain, String(decrypted, Charsets.UTF_8))
        // Encryption is deterministic (fixed IV) and matches the decrypted reference plaintext.
        val reencrypted = CloudGallery.aesCrypt(expectedBodyPlain.toByteArray(Charsets.UTF_8), encrypt = true)
        assertArrayEquals(body, Base64.getEncoder().encodeToString(reencrypted).toByteArray(Charsets.US_ASCII))
    }

    @Test
    fun aesCryptRoundTrips() {
        val plain = "hello cloud gallery — 日常".toByteArray(Charsets.UTF_8)
        val encrypted = CloudGallery.aesCrypt(plain, encrypt = true)
        assertFalse(plain.contentEquals(encrypted))
        assertArrayEquals(plain, CloudGallery.aesCrypt(encrypted, encrypt = false))
    }

    @Test
    fun imageMagicIsRecognised() {
        assertTrue(CloudGallery.looksLikeImage("GIF89a...".toByteArray()))
        assertTrue(CloudGallery.looksLikeImage(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)))
        assertTrue(CloudGallery.looksLikeImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertFalse(CloudGallery.looksLikeImage(byteArrayOf(0x47, 0x49, 0x46)))
        assertFalse(CloudGallery.looksLikeImage("not an image".toByteArray()))
    }

    @Test
    fun directImageDownloadPassesThrough() {
        val gif = "GIF89a direct payload".toByteArray()
        assertSame(gif, CloudGallery.decodeDownload(gif))
    }

    @Test
    fun encodedDownloadIsDecoded() {
        // Server encoding from the Python reference: 32 chars padding, URL-encoded
        // reversed Base64, 32 chars padding; decodeDownload must return the GIF bytes.
        val encoded = ("P".repeat(32) +
            "%2FDwJmUCJjISIg8hHdwxGakBGXYRFUMhERAxDO0ADLoQCIcgBFQwACEAAhlDOGl0R" +
            "Q".repeat(32)).toByteArray(Charsets.US_ASCII)
        val expected = byteArrayOf(
            0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09,
            0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19,
            0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x00, 0xFF.toByte(),
        )
        assertArrayEquals(expected, CloudGallery.decodeDownload(encoded))
    }

    @Test
    fun shortOrNonImageDownloadsAreRejected() {
        for (bad in listOf(
            "short".toByteArray(),
            "x".repeat(100).toByteArray(), // valid length but no image inside
        )) {
            try {
                CloudGallery.decodeDownload(bad)
                fail("expected CloudException")
            } catch (_: CloudGallery.CloudException) {
            }
        }
    }

    @Test
    fun categoryNameDependsOnScreenSize() {
        assertEquals("日常_IDM", CloudGallery.categoryName("日常", 32, 32))
        assertEquals("Holidays_IDM", CloudGallery.categoryName("Holidays", 64, 16))
        assertEquals("iDotMatrix", CloudGallery.categoryName("Daily", 16, 32))
        assertEquals("iDotMatrix", CloudGallery.categoryName("Daily", 64, 32))
    }

    @Test
    fun categoriesIncludeTheExpectedVendorNames() {
        assertEquals(listOf("日常", "节日", "表情", "创意", "商业"), CloudGallery.CATEGORIES.map { it.first })
        assertEquals(listOf("Daily", "Holidays", "Emoji", "Creative", "Business"), CloudGallery.CATEGORIES.map { it.second })
    }
}

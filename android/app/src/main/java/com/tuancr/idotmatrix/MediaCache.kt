package com.tuancr.idotmatrix

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bounded folder of generated files, addressed by the content they were made from. Files
 * appear complete or not at all, and one key is only produced once at a time: a background
 * pre-conversion and a send that need the same result share the work.
 */
class MediaCache(private val dir: File, private val maxBytes: Long) {

    private val inFlight = ConcurrentHashMap<String, CountDownLatch>()

    fun getOrPut(key: String, produce: () -> ByteArray): ByteArray {
        read(key)?.let { return it }
        val latch = CountDownLatch(1)
        val other = inFlight.putIfAbsent(key, latch)
        if (other != null) {
            other.await(30, TimeUnit.SECONDS)
            return read(key) ?: produce()
        }
        try {
            val data = read(key) ?: produce().also { write(key, it) }
            return data
        } finally {
            inFlight.remove(key, latch)
            latch.countDown()
        }
    }

    private fun read(key: String): ByteArray? {
        val file = File(dir, key)
        return try {
            if (!file.isFile) return null
            file.setLastModified(System.currentTimeMillis()) // the oldest *used* file goes first
            file.readBytes()
        } catch (_: IOException) {
            null
        }
    }

    private fun write(key: String, data: ByteArray) {
        try {
            writeAtomically(File(dir, key), data)
            trim(dir, maxBytes)
        } catch (_: IOException) {
            // no space: the result is still used, only not remembered
        }
    }

    companion object {
        fun keyOf(vararg parts: Any, content: ByteArray? = null): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(parts.joinToString("|").toByteArray())
            content?.let { digest.update(it) }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun writeAtomically(file: File, data: ByteArray) {
            val parent = file.parentFile ?: throw IOException("no folder for $file")
            parent.mkdirs()
            val temp = File.createTempFile("tmp", null, parent)
            try {
                temp.writeBytes(data)
                if (!temp.renameTo(file)) throw IOException("could not rename to $file")
            } finally {
                temp.delete() // does nothing after the rename
            }
        }

        /** Deletes the files not used for the longest time until [dir] is below [maxBytes]. */
        fun trim(dir: File, maxBytes: Long) {
            val files = dir.listFiles()?.map { Triple(it, it.lastModified(), it.length()) } ?: return
            var total = files.sumOf { it.third }
            for ((file, _, size) in files.sortedBy { it.second }) {
                if (total <= maxBytes) return
                if (file.delete()) total -= size
            }
        }
    }
}

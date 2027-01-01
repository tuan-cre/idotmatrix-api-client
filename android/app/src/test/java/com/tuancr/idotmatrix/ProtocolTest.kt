package com.tuancr.idotmatrix

import java.util.Calendar
import java.util.GregorianCalendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app has to send the same bytes as the Python library, see tools/protocol_vectors.py. */
class ProtocolTest {

    private val vectors: Map<String, List<String>> =
        javaClass.getResource("/protocol_vectors.txt")!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.split(" ").let { it[0] to it.drop(1) } }

    private fun hex(data: ByteArray) = data.joinToString("") { "%02x".format(it) }

    private fun check(name: String, vararg commands: ByteArray) =
        assertEquals(name, vectors.getValue(name), commands.map { hex(it) })

    private fun checkUpload(name: String, chunks: List<List<ByteArray>>) {
        assertTrue(chunks.flatten().all { it.size <= Protocol.BLE_PACKET_SIZE })
        check(name, *chunks.map { chunk -> chunk.reduce { a, b -> a + b } }.toTypedArray())
    }

    private val gif = ByteArray(9000) { ((it * 7 + it / 256) % 256).toByte() }
    private val pixels = ByteArray(32 * 32 * 3) { ((it * 13) % 256).toByte() }

    @Test
    fun commandsMatchThePythonLibrary() {
        check("brightness", Protocol.brightnessCommand(55))
        check("screen_on", Protocol.screenOnOffCommand(true))
        check("screen_off", Protocol.screenOnOffCommand(false))
        check("flip", Protocol.flipCommand(true))
        check("freeze", Protocol.freezeCommand())
        check("reset", Protocol.resetCommand())
        check("set_time", Protocol.setTimeCommand(GregorianCalendar(2026, Calendar.DECEMBER, 27, 13, 14, 15)))
        check("color", Protocol.fullscreenColorCommand(1, 2, 250))
        check("clock", Protocol.clockCommand(3, showDate = true, hour24 = false, r = 9, g = 8, b = 7))
        check("countdown", Protocol.countdownCommand(1, 5, 30))
        check("chronograph", Protocol.chronographCommand(1))
        check("scoreboard", Protocol.scoreboardCommand(12, 999))
        check("eco_on", Protocol.ecoCommand(true, 22, 5, 6, 10, 20))
        check("eco_off", Protocol.ecoCommand(false, 22, 0, 6, 0, 10))
        check("effect", Protocol.effectCommand(2, listOf(intArrayOf(255, 0, 0), intArrayOf(0, 255, 0), intArrayOf(0, 0, 255))))
        check("microphone", Protocol.microphoneCommand(2, 70))
        check("delete_slots", Protocol.deleteMaterialsCommand(listOf(0, 5, 11)))
        check("graffiti", *Protocol.graffitiCommands(4, 5, 6, listOf(0 to 0, 31 to 2)).toTypedArray())
        check("alarm_off", Protocol.disableAlarmCommand(1, 7, 30, 300, true, setOf(0, 6)))
        check(
            "text",
            Protocol.textCommand(ByteArray(40) { it.toByte() }, 2, 1, 95, 1, intArrayOf(10, 20, 30), 0, intArrayOf(0, 0, 0)),
        )
    }

    @Test
    fun uploadsMatchThePythonLibrary() {
        checkUpload("image", Protocol.createStaticImagePackets(pixels))
        checkUpload("image_slot", Protocol.createStaticImagePackets(pixels, index = 4))
        checkUpload("gif", Protocol.createGifPackets(gif))
        checkUpload("gif_slot", Protocol.createGifPackets(gif, index = 3))
        checkUpload(
            "alarm",
            Protocol.createAlarmPackets(gif, 2, Protocol.alarmFlags(true, setOf(0, 4)), 7, 30, 300, true, Protocol.BLE_PACKET_SIZE),
        )
    }

    @Test
    fun uploadHeadersCarrySlotAndDisplayTime() {
        val image = Protocol.createStaticImagePackets(pixels, index = 4, displayTimeSeconds = 300).first().first()
        assertEquals(4, image[15].toInt() and 0xFF)
        assertEquals(300 and 0xFF, image[13].toInt() and 0xFF)
        assertEquals(300 shr 8, image[14].toInt() and 0xFF)

        val gifPacket = Protocol.createGifPackets(gif, index = 4, displayTimeSeconds = 300).first().first()
        assertEquals(4, gifPacket[15].toInt() and 0xFF)
        assertEquals(300 and 0xFF, gifPacket[13].toInt() and 0xFF)
        assertEquals(300 shr 8, gifPacket[14].toInt() and 0xFF)

        // Defaults: "Show now" in the slot field for pictures, 5 seconds display time.
        val defaultImage = Protocol.createStaticImagePackets(pixels, index = 4).first().first()
        assertEquals(4, defaultImage[15].toInt() and 0xFF)
        assertEquals(Protocol.DEFAULT_DISPLAY_TIME_SECONDS, defaultImage[13].toInt() and 0xFF)
        assertEquals(0, defaultImage[14].toInt() and 0xFF)
        val showNow = Protocol.createStaticImagePackets(pixels, index = Protocol.INDEX_SHOW_NOW).first().first()
        assertEquals(Protocol.INDEX_SHOW_NOW, showNow[15].toInt() and 0xFF)
    }

    @Test
    fun drawingCommandsFitIntoOneWrite() {
        val cells = List(1024) { it % 32 to it / 32 }
        for (packetSize in listOf(20, 182, 509, 512)) {
            val commands = Protocol.graffitiCommands(1, 2, 3, cells, Protocol.graffitiPixelsPerCommand(packetSize))
            assertTrue(commands.all { it.size <= packetSize })
            assertEquals(1024, commands.sumOf { (it.size - 8) / 2 })
        }
    }

    @Test
    fun uploadAnswersAreRecognised() {
        fun answer(status: Int) = Protocol.parseUploadNotification(byteArrayOf(5, 0, 1, 0, status.toByte()))
        assertEquals(Protocol.UploadStatus.NEXT, answer(1))
        assertEquals(Protocol.UploadStatus.FINISHED, answer(3))
        assertNull(Protocol.parseUploadNotification(byteArrayOf(5, 0, 4)))
    }
}

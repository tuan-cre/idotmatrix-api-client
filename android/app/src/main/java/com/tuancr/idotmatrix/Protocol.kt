package com.tuancr.idotmatrix

import java.util.Calendar
import java.util.zip.CRC32

/**
 * The iDotMatrix wire protocol, ported from `idotmatrix/protocol.py` and the modules of the
 * Python library in this repository (which were reverse engineered from the official app's
 * `BleProtocolN.java`). See `docs/DEVICE-PROTOCOL.md` for the behaviour notes behind these bytes.
 *
 * A command is `[length(2, little endian), opcode, subcommand, ...payload]`, sent to
 * characteristic fa02; answers/acknowledgements arrive as notifications on fa03.
 */
object Protocol {

    data class Command(val opcode: Int, val subcommand: Int)

    val FREEZE_SCREEN = Command(3, 0) // toggles
    val RESET = Command(3, 0x80)
    val SET_SPEED = Command(3, 1) // not acknowledged
    val SET_TIME = Command(1, 0x80)
    val BRIGHTNESS = Command(4, 0x80)
    val SCREEN_FLIP = Command(6, 0x80)
    val SCREEN_ON_OFF = Command(7, 1)
    val SET_JOINT = Command(12, 0x80) // not acknowledged
    val DELETE_MATERIALS = Command(2, 1)

    val CLOCK = Command(6, 1)
    val FULLSCREEN_COLOR = Command(2, 2)
    val EFFECT = Command(3, 2)
    val COUNTDOWN = Command(8, 0x80)
    val CHRONOGRAPH = Command(9, 0x80)
    val SCOREBOARD = Command(10, 0x80)
    val ECO = Command(2, 0x80)
    val GRAFFITI = Command(5, 1) // pixels, the length is two bytes
    val MICROPHONE_MODE = Command(11, 0x80)
    val IMAGE_RHYTHM = Command(0, 2) // phone microphone data
    val ALARM = Command(0, 0x80) // with a picture behind a 24 byte header, see AlarmModule

    /** Commands the device acknowledges (see `util/command_ack.py` in the Python library). */
    val ACKNOWLEDGED_COMMANDS: Set<Command> = setOf(
        BRIGHTNESS, SCREEN_FLIP, SCREEN_ON_OFF, CLOCK, FULLSCREEN_COLOR, EFFECT,
        COUNTDOWN, CHRONOGRAPH, SCOREBOARD, MICROPHONE_MODE, DELETE_MATERIALS,
    )

    fun buildCommand(command: Command, vararg payload: Int): ByteArray {
        val length = 4 + payload.size
        val out = ByteArray(length)
        out[0] = (length % 256).toByte()
        out[1] = (length / 256).toByte()
        out[2] = command.opcode.toByte()
        out[3] = command.subcommand.toByte()
        payload.forEachIndexed { i, byte -> out[4 + i] = (byte and 0xFF).toByte() }
        return out
    }

    fun isAcknowledgedCommand(data: ByteArray): Boolean =
        data.size >= 5 && Command(data[2].toInt() and 0xFF, data[3].toInt() and 0xFF) in ACKNOWLEDGED_COMMANDS

    // --- simple commands (ports of the Python modules' payloads) ---

    fun brightnessCommand(percent: Int): ByteArray {
        require(percent in 5..100) { "brightness must be 5..100, got $percent" }
        return buildCommand(BRIGHTNESS, percent)
    }

    fun screenOnOffCommand(on: Boolean): ByteArray =
        buildCommand(SCREEN_ON_OFF, if (on) 1 else 0)

    fun flipCommand(flipped: Boolean): ByteArray =
        buildCommand(SCREEN_FLIP, if (flipped) 1 else 0)

    fun fullscreenColorCommand(r: Int, g: Int, b: Int): ByteArray =
        buildCommand(FULLSCREEN_COLOR, r and 0xFF, g and 0xFF, b and 0xFF)

    /** Port of `ClockModule._create_payload`: style 0..7, date flag 128, 24h flag 64. */
    fun clockCommand(style: Int, showDate: Boolean, hour24: Boolean, r: Int, g: Int, b: Int): ByteArray {
        require(style in 0..7) { "clock style must be 0..7, got $style" }
        val flags = (style or (if (showDate) 128 else 0) or (if (hour24) 64 else 0))
        return buildCommand(CLOCK, flags, r and 0xFF, g and 0xFF, b and 0xFF)
    }

    /**
     * Port of `CommonModule._create_set_time_command`. The device answers with its device info,
     * so this doubles as the "who are you" request.
     */
    fun setTimeCommand(now: Calendar = Calendar.getInstance()): ByteArray {
        // Python datetime.weekday(): Mon=0..Sun=6, +1. Calendar: Sun=1..Sat=7.
        val pythonWeekdayPlusOne = ((now.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1
        return buildCommand(
            SET_TIME,
            now.get(Calendar.YEAR) % 100,
            now.get(Calendar.MONTH) + 1,
            now.get(Calendar.DAY_OF_MONTH),
            pythonWeekdayPlusOne,
            now.get(Calendar.HOUR_OF_DAY),
            now.get(Calendar.MINUTE),
            now.get(Calendar.SECOND),
        )
    }

    // --- device info ---

    enum class ScreenSize(val width: Int, val height: Int, val typeCode: Int) {
        SIZE_16x16(16, 16, 1),
        SIZE_32x32(32, 32, 3),
        SIZE_64x64(64, 64, 4),
        SIZE_24x48(48, 24, 6); // 48 wide, 24 high

        override fun toString(): String = "${width}x$height"

        companion object {
            fun fromTypeCode(code: Int): ScreenSize? = entries.firstOrNull { it.typeCode == code }
        }
    }

    data class DeviceInfo(
        val firmwareVersion: String,
        val switchStatus: Int,
        val screenType: Int,
        val passwordProtected: Boolean,
    ) {
        val screenSize: ScreenSize? get() = ScreenSize.fromTypeCode(screenType)
    }

    /** Port of `parse_device_info`: `09 00 01 80 <major> <minor> <?> <type> <password>`. */
    fun parseDeviceInfo(notification: ByteArray): DeviceInfo? {
        if (notification.size < 9) return null
        if ((notification[2].toInt() and 0xFF) != SET_TIME.opcode ||
            (notification[3].toInt() and 0xFF) != SET_TIME.subcommand
        ) return null
        return DeviceInfo(
            firmwareVersion = "${notification[4].toInt() and 0xFF}.${(notification[5].toInt() and 0xFF).toString().padStart(2, '0')}",
            switchStatus = notification[6].toInt() and 0xFF,
            screenType = notification[7].toInt() and 0xFF,
            passwordProtected = (notification[8].toInt() and 0xFF) == 1,
        )
    }

    // --- upload acknowledgements ---

    enum class UploadStatus { NEXT, FINISHED, ERROR }

    const val TYPE_DIY_IMAGE = 0
    const val TYPE_GIF = 1
    const val TYPE_STATIC_IMAGE = 2

    /**
     * Port of `parse_upload_notification`: during an upload each 4096-byte chunk is answered with
     * `05 00 <type> 00 <status>`. The next chunk must not be sent before this ack arrives.
     */
    fun parseUploadNotification(data: ByteArray): UploadStatus? {
        if (data.size >= 5 && (data[0].toInt() and 0xFF) == 5 && (data[1].toInt() and 0xFF) == 0 &&
            (data[2].toInt() and 0xFF) == 0 && (data[3].toInt() and 0xFF) == 0x80
        ) {
            // acknowledgement of each part of an alarm upload
            return if ((data[4].toInt() and 0xFF) == 3) UploadStatus.NEXT else null
        }
        if (data.size < 5 || (data[0].toInt() and 0xFF) != 5 ||
            (data[1].toInt() and 0xFF) != 0 || (data[3].toInt() and 0xFF) != 0
        ) return null
        val uploadType = data[2].toInt() and 0xFF
        val status = data[4].toInt() and 0xFF
        return when (uploadType) {
            TYPE_DIY_IMAGE -> when (status) {
                2 -> UploadStatus.NEXT
                0, 1 -> UploadStatus.FINISHED
                else -> null
            }
            TYPE_GIF, TYPE_STATIC_IMAGE -> when (status) {
                1 -> UploadStatus.NEXT
                3 -> UploadStatus.FINISHED
                0, 2 -> UploadStatus.ERROR
                else -> null
            }
            else -> null
        }
    }

    // --- static image upload packets (port of ImageModule._create_static_image_data_packets) ---

    const val HEADER_SIZE_STATIC_IMAGE = 16
    const val CHUNK_SIZE_4096 = 4096

    /** 0..11 are the device slots; 13 shows the image right away (the official app's "show now"). */
    const val INDEX_SHOW_NOW = 13
    const val DEFAULT_DISPLAY_TIME_SECONDS = 5

    /** BLE packet size used by the official app when MTU negotiation is on (509 payload bytes). */
    const val BLE_PACKET_SIZE = 509

    fun splitIntoChunks(data: ByteArray, chunkSize: Int): List<ByteArray> {
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + chunkSize, data.size)
            chunks.add(data.copyOfRange(offset, end))
            offset = end
        }
        return chunks
    }

    /**
     * Builds the upload for a static picture: the data (a PNG of the screen size, or raw RGB)
     * is cut into 4096-byte chunks, each with a 16-byte header (length, type 2, sequence flag,
     * total length, CRC32 of the whole data, display time, index), then each chunk is split
     * into BLE packets. Outer list = 4K chunks (wait for the ack between them), inner = packets.
     */
    fun createStaticImagePackets(
        imageData: ByteArray,
        blePacketSize: Int = BLE_PACKET_SIZE,
        index: Int = INDEX_SHOW_NOW,
        displayTimeSeconds: Int = DEFAULT_DISPLAY_TIME_SECONDS,
    ): List<List<ByteArray>> {
        val crc = CRC32().apply { update(imageData) }.value
        val dataChunks = splitIntoChunks(imageData, CHUNK_SIZE_4096)
        return dataChunks.mapIndexed { i, chunk ->
            val header = ByteArray(HEADER_SIZE_STATIC_IMAGE)
            val chunkLength = chunk.size + HEADER_SIZE_STATIC_IMAGE
            header[0] = (chunkLength % 256).toByte()
            header[1] = (chunkLength / 256).toByte()
            header[2] = TYPE_STATIC_IMAGE.toByte()
            header[3] = 0
            header[4] = (if (i > 0) 2 else 0).toByte() // continuation / first chunk
            putInt32Le(header, 5, imageData.size)
            putInt32Le(header, 9, crc.toInt())
            header[13] = (displayTimeSeconds % 256).toByte()
            header[14] = (displayTimeSeconds / 256).toByte()
            header[15] = index.toByte()
            splitIntoChunks(header + chunk, blePacketSize)
        }
    }

    // --- the remaining stock modes (ports of the Python modules' payloads) ---

    fun freezeCommand(): ByteArray = buildCommand(FREEZE_SCREEN)

    fun resetCommand(): ByteArray = buildCommand(RESET)

    fun setSpeedCommand(speed: Int): ByteArray {
        require(speed in 0..255) { "speed must be 0..255, got $speed" }
        return buildCommand(SET_SPEED, speed)
    }

    /** Port of `EffectModule._compute_payload`. Note the length byte quirk: it is 6 + number of colors. */
    fun effectCommand(style: Int, colors: List<IntArray>): ByteArray {
        require(style in 0..6) { "effect style must be 0..6, got $style" }
        require(colors.size in 2..7) { "effect needs 2..7 colors, got ${colors.size}" }
        val payload = mutableListOf(style, 90, colors.size)
        for (c in colors) {
            require(c.size >= 3) { "each effect color needs r, g, b" }
            payload += (c[0] and 0xFF); payload += (c[1] and 0xFF); payload += (c[2] and 0xFF)
        }
        val out = ByteArray(4 + payload.size)
        val declaredLength = 6 + colors.size // the app writes this, not the real length; the device accepts it
        out[0] = (declaredLength % 256).toByte()
        out[1] = (declaredLength / 256).toByte()
        out[2] = EFFECT.opcode.toByte(); out[3] = EFFECT.subcommand.toByte()
        payload.forEachIndexed { i, b -> out[4 + i] = b.toByte() }
        return out
    }

    /** modes: 0 stop, 1 start, 2 pause (resends the start time), 3 resume (same). */
    fun countdownCommand(mode: Int, minutes: Int, seconds: Int): ByteArray {
        require(mode in 0..3) { "countdown mode must be 0..3, got $mode" }
        require(minutes in 0..59 && seconds in 0..59) { "countdown minutes/seconds must be 0..59" }
        return buildCommand(COUNTDOWN, mode, minutes, seconds)
    }

    /** modes: 0 reset, 1 start from zero, 2 pause, 3 continue. */
    fun chronographCommand(mode: Int): ByteArray {
        require(mode in 0..3) { "chronograph mode must be 0..3, got $mode" }
        return buildCommand(CHRONOGRAPH, mode)
    }

    fun scoreboardCommand(count1: Int, count2: Int, maxCount: Int = 999): ByteArray {
        val c1 = count1.coerceIn(0, maxCount)
        val c2 = count2.coerceIn(0, maxCount)
        return buildCommand(SCOREBOARD, c1 % 256, (c1 / 256) % 256, c2 % 256, (c2 / 256) % 256)
    }

    fun ecoCommand(
        enabled: Boolean, startHour: Int, startMinute: Int,
        endHour: Int, endMinute: Int, ecoBrightness: Int,
    ): ByteArray {
        require(startHour in 0..23 && endHour in 0..23) { "eco hours must be 0..23" }
        require(startMinute in 0..59 && endMinute in 0..59) { "eco minutes must be 0..59" }
        require(ecoBrightness in 0..255) { "eco brightness must be 0..255" }
        return buildCommand(
            ECO, if (enabled) 1 else 0, startHour, startMinute, endHour, endMinute, ecoBrightness,
        )
    }

    /** Device-microphone music scene (1..255, the app offers 1..4) and sensitivity 0..100. */
    fun microphoneCommand(scene: Int, sensitivity: Int): ByteArray {
        require(scene in 1..255) { "microphone scene must be 1..255, got $scene" }
        require(sensitivity in 0..100) { "microphone sensitivity must be 0..100" }
        return buildCommand(MICROPHONE_MODE, scene, sensitivity)
    }

    /** One frame of the phone-microphone "level" scenes: `06 00 00 02 <level> <scene>`.
     *  [value] is the loudness (1..12 on the wire), [scene] picks the animation (1..5:
     *  dancer, heart, pseudo-spectrum, face, lips). */
    fun imageRhythmCommand(value: Int, scene: Int = 1): ByteArray {
        require(value in 0..255) { "rhythm value must be 0..255, got $value" }
        require(scene in 1..5) { "rhythm scene must be 1..5, got $scene" }
        return buildCommand(IMAGE_RHYTHM, value, scene)
    }

    /** One frame of the phone-microphone FFT "spectrum" scenes, exactly 21 bytes:
     *  `21 00 01 02 <scene> <16 bands>`. The leading `21 00` is a fixed marker of the
     *  official app (not a length), [scene] is 0..4 (center bars, row colors, pulsing
     *  heart, center spectrum, top+bottom bars) and each band is clamped to 0..12.
     *  Source: original-hardware captures in piggei/IDotMatrix-ESP32-Emulator PROTOCOL.md. */
    fun rhythmWaveCommand(scene: Int, bands: IntArray): ByteArray {
        require(scene in 0..4) { "spectrum scene must be 0..4, got $scene" }
        require(bands.size == 16) { "spectrum needs exactly 16 bands, got ${bands.size}" }
        val out = ByteArray(21)
        out[0] = 0x21
        out[1] = 0x00
        out[2] = 0x01
        out[3] = 0x02
        out[4] = scene.toByte()
        for (i in 0 until 16) {
            out[5 + i] = bands[i].coerceIn(0, 12).toByte()
        }
        return out
    }

    fun deleteMaterialsCommand(slots: List<Int>): ByteArray {
        require(slots.all { it in 0..11 }) { "slots must be 0..11" }
        return buildCommand(DELETE_MATERIALS, slots.size, *slots.toIntArray())
    }

    /** The device takes at most this many pixels per drawing command. */
    const val MAX_GRAFFITI_PIXELS = 255

    /** How many pixels fit into one BLE write of [blePacketSize] bytes (8 bytes header, 2 per pixel). */
    fun graffitiPixelsPerCommand(blePacketSize: Int): Int =
        ((blePacketSize - 8) / 2).coerceIn(1, MAX_GRAFFITI_PIXELS)

    /**
     * Graffiti (drawing) commands, port of `GraffitiModule.set_pixels`: longer lists are split
     * into commands of at most [maxPixels]. Payload: mode 0, r, g, b, then x/y pairs. A full
     * command of 255 pixels is 518 bytes, more than Android writes at once (512), so callers
     * pass [graffitiPixelsPerCommand]. Coordinates are validated by the caller.
     */
    fun graffitiCommands(
        r: Int, g: Int, b: Int, pixels: List<Pair<Int, Int>>, maxPixels: Int = MAX_GRAFFITI_PIXELS,
    ): List<ByteArray> {
        require(maxPixels in 1..MAX_GRAFFITI_PIXELS) { "maxPixels must be 1..255, got $maxPixels" }
        val chunks = if (pixels.isEmpty()) listOf(emptyList()) else pixels.chunked(maxPixels)
        return chunks.map { part ->
            val payload = IntArray(4 + part.size * 2)
            payload[0] = 0; payload[1] = r and 0xFF; payload[2] = g and 0xFF; payload[3] = b and 0xFF
            part.forEachIndexed { i, (x, y) ->
                payload[4 + i * 2] = x and 0xFF
                payload[5 + i * 2] = y and 0xFF
            }
            buildCommand(GRAFFITI, *payload)
        }
    }

    /**
     * Scrolling-text packet, port of `TextModule._build_string_packet`: a 16-byte header
     * (total length, type 3, packet length, CRC32 of the rest, footer 12) followed by metadata
     * and the per-character bitmaps produced by [TextRenderer].
     */
    fun textCommand(
        textBitmaps: ByteArray,
        numChars: Int,
        textMode: Int,
        speed: Int,
        textColorMode: Int,
        textColor: IntArray,
        textBgMode: Int,
        textBgColor: IntArray,
    ): ByteArray {
        require(speed in 0..255 && textMode in 0..255 && textColorMode in 0..255) { "text values must be bytes" }
        val metadata = ByteArray(14)
        metadata[0] = (numChars % 256).toByte()
        metadata[1] = (numChars / 256).toByte()
        metadata[2] = 0
        metadata[3] = 1
        metadata[4] = textMode.toByte()
        metadata[5] = speed.toByte()
        metadata[6] = textColorMode.toByte()
        metadata[7] = textColor[0].toByte(); metadata[8] = textColor[1].toByte(); metadata[9] = textColor[2].toByte()
        metadata[10] = textBgMode.toByte()
        metadata[11] = textBgColor[0].toByte(); metadata[12] = textBgColor[1].toByte(); metadata[13] = textBgColor[2].toByte()
        val packet = metadata + textBitmaps
        require(16 + packet.size <= 0xFFFF) { "text is too long for one packet" }

        val header = ByteArray(16)
        val totalLength = 16 + packet.size
        header[0] = (totalLength % 256).toByte()
        header[1] = (totalLength / 256).toByte()
        header[2] = 3 // upload type: text
        header[3] = 0
        header[4] = 0
        putInt32Le(header, 5, packet.size)
        val crc = CRC32().apply { update(packet) }.value.toInt()
        putInt32Le(header, 9, crc)
        header[15] = 12
        return header + packet
    }

    // --- GIF upload packets (port of GifModule.create_gif_data_packets) ---

    const val HEADER_SIZE_GIF = 16

    /**
     * GIF variant of the 16-byte chunk header (type 1). Byte 15 is the index: 13 = show now,
     * 0..11 = store in that slot. For index 12 the display-time bytes stay 0 (the app's
     * special case); otherwise they hold the display time in seconds, little endian.
     */
    fun createGifPackets(
        gifData: ByteArray,
        blePacketSize: Int = BLE_PACKET_SIZE,
        index: Int = INDEX_SHOW_NOW,
        displayTimeSeconds: Int = DEFAULT_DISPLAY_TIME_SECONDS,
    ): List<List<ByteArray>> {
        require(gifData.isNotEmpty()) { "GIF data cannot be empty" }
        val crc = CRC32().apply { update(gifData) }.value.toInt()
        return splitIntoChunks(gifData, CHUNK_SIZE_4096).mapIndexed { i, chunk ->
            val header = ByteArray(HEADER_SIZE_GIF)
            val packetLength = chunk.size + HEADER_SIZE_GIF
            header[0] = (packetLength % 256).toByte()
            header[1] = (packetLength / 256).toByte()
            header[2] = TYPE_GIF.toByte()
            header[3] = 0
            header[4] = (if (i > 0) 2 else 0).toByte()
            putInt32Le(header, 5, gifData.size)
            putInt32Le(header, 9, crc)
            if (index != 12) {
                header[13] = (displayTimeSeconds % 256).toByte()
                header[14] = (displayTimeSeconds / 256).toByte()
            }
            header[15] = (index and 0xFF).toByte()
            splitIntoChunks(header + chunk, blePacketSize)
        }
    }

    // --- alarms (port of AlarmModule) ---

    const val HEADER_SIZE_ALARM = 24
    const val PICTURE_TYPE_GIF = 1
    const val PICTURE_ID_OFFSET = 20

    /** Bit 0: alarm on; bits 1..7: repeat days Monday(0)..Sunday(6); none = once. */
    fun alarmFlags(enabled: Boolean, weekdays: Set<Int>): Int {
        require(weekdays.all { it in 0..6 }) { "weekdays must be 0 (Monday) to 6 (Sunday)" }
        var flags = if (enabled) 1 else 0
        for (day in weekdays) flags = flags or (1 shl (day + 1))
        return flags
    }

    /** Switches an alarm off by sending its settings with the enabled bit cleared, no picture. */
    fun disableAlarmCommand(
        slot: Int, hour: Int, minute: Int, ringDurationSeconds: Int, buzzer: Boolean,
        weekdays: Set<Int> = emptySet(),
    ): ByteArray = buildCommand(
        ALARM, slot, alarmFlags(false, weekdays), hour, minute,
        ringDurationSeconds % 256, (ringDurationSeconds / 256) % 256,
        PICTURE_TYPE_GIF, if (buzzer) 1 else 0,
    )

    /**
     * Alarm picture packets: the GIF split into 4096-byte parts, each behind a 24-byte header
     * with the alarm settings, first/continuation flag, total length and CRC32. Every part is
     * acknowledged by the device (`05 00 00 80 03`).
     */
    fun createAlarmPackets(
        gifData: ByteArray,
        slot: Int,
        flags: Int,
        hour: Int,
        minute: Int,
        ringDurationSeconds: Int,
        buzzer: Boolean,
        blePacketSize: Int = BLE_PACKET_SIZE,
    ): List<List<ByteArray>> {
        require(gifData.isNotEmpty()) { "alarm picture (GIF data) cannot be empty" }
        require(slot in 0..9) { "alarm slot must be 0..9, got $slot" }
        require(hour in 0..23) { "alarm hour must be 0..23, got $hour" }
        require(minute in 0..59) { "alarm minute must be 0..59, got $minute" }
        require(ringDurationSeconds in 1..0xFFFF) { "ring duration must be 1..65535 seconds" }
        val crc = CRC32().apply { update(gifData) }.value.toInt()
        return splitIntoChunks(gifData, CHUNK_SIZE_4096).mapIndexed { i, part ->
            val header = ByteArray(HEADER_SIZE_ALARM)
            val packetLength = HEADER_SIZE_ALARM + part.size
            header[0] = (packetLength % 256).toByte()
            header[1] = (packetLength / 256).toByte()
            header[2] = ALARM.opcode.toByte()
            header[3] = ALARM.subcommand.toByte()
            header[4] = slot.toByte()
            header[5] = flags.toByte()
            header[6] = hour.toByte()
            header[7] = minute.toByte()
            header[8] = (ringDurationSeconds % 256).toByte()
            header[9] = (ringDurationSeconds / 256).toByte()
            header[10] = PICTURE_TYPE_GIF.toByte()
            header[11] = (if (buzzer) 1 else 0).toByte()
            header[12] = (if (i > 0) 2 else 0).toByte() // 0 = first part, 2 = following parts
            putInt32Le(header, 13, gifData.size)
            putInt32Le(header, 17, crc)
            // bytes 21 and 22 stay 0
            header[23] = (slot + PICTURE_ID_OFFSET).toByte()
            splitIntoChunks(header + part, blePacketSize)
        }
    }

    private fun putInt32Le(target: ByteArray, offset: Int, value: Int) {
        target[offset] = value.toByte()
        target[offset + 1] = (value ushr 8).toByte()
        target[offset + 2] = (value ushr 16).toByte()
        target[offset + 3] = (value ushr 24).toByte()
    }
}

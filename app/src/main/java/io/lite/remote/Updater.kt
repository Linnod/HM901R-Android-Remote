package io.lite.remote

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.CRC32

private const val SECTOR = 512
private const val IMAGE_SIZE = 0x4800 * SECTOR
private const val DATA_START = 10 * SECTOR
private const val MAX_SIZE = IMAGE_SIZE + DATA_START
private const val BLOCK = 8192
private const val GOOD = 0x474f4f44L

private fun verify(valid: Boolean, message: String) {
    if (!valid) throw UserError(message)
}

// The IMG uses Rockchip's non-reflected polynomial. The transfer uses the standard zlib CRC32.
private val rockTable = IntArray(256) { index ->
    var word = index shl 24
    repeat(8) { word = (word shl 1) xor if (word < 0) 0x04c10db7 else 0 }
    word
}

private fun rock(bytes: ByteArray, start: Int, length: Int, seed: Int = 0): Int {
    var crc = seed
    for (i in start until start + length)
        crc = (crc shl 8) xor rockTable[(crc ushr 24) xor (bytes[i].toInt() and 255)]
    return crc
}

private fun ByteBuffer.uint(offset: Int) = getInt(offset).toLong() and 0xffffffffL
private fun ByteBuffer.zeroPadding(start: Int) = (start until SECTOR).all { get(it) == 0.toByte() }
private fun sector(packet: ByteArray, i: Int) =
    (packet[SECTOR + i / 4].toInt() ushr (2 * (i % 4))) and 3

private fun verifyFullImage(packet: ByteArray, expected: Int) {
    verify(sector(packet, 0) == 1, "Missing Native image header.")
    val header = ByteBuffer.wrap(packet, DATA_START, SECTOR).slice().order(ByteOrder.LITTLE_ENDIAN)
    val total = header.getInt(8)
    val count = header.getInt(12)
    val entry = header.uint(16)
    verify(header.getInt(0) == 0x31414e4c && header.getInt(4) == 2 && count in 1..8 &&
        total in (SECTOR + 1)..IMAGE_SIZE && entry and 1L != 0L && header.zeroPadding(24 + count * 12),
        "Invalid Native header.")
    var end = 0x03020000L
    var length = SECTOR.toLong()
    var executable = false
    for (i in 0 until count) {
        val at = 24 + i * 12
        val address = header.uint(at)
        val size = header.uint(at + 4)
        val memory = header.uint(at + 8)
        verify(address >= end && (address or size or memory) and 3L == 0L &&
            size in 1..memory && address + memory <= 0x03090000L, "Invalid Native segment.")
        end = address + memory
        length += size
        if (entry in address until address + size) executable = true
    }
    verify(length == total.toLong() && executable, "Invalid Native entry or length.")

    // Check both the reconstructed image and its payload without allocating a second 9 MiB buffer.
    val zero = ByteArray(SECTOR)
    val erased = ByteArray(SECTOR) { -1 }
    var next = DATA_START
    var imageCrc = 0
    var payloadCrc = 0
    for (i in 0 until IMAGE_SIZE / SECTOR) {
        val source = when (sector(packet, i)) {
            1 -> packet
            2 -> zero
            else -> erased
        }
        val offset = if (source === packet) next else 0
        if (source === packet) next += SECTOR
        imageCrc = rock(source, offset, SECTOR, imageCrc)
        val remaining = total - i * SECTOR
        if (i > 0 && remaining > 0) payloadCrc = rock(source, offset, minOf(SECTOR, remaining), payloadCrc)
    }
    verify(payloadCrc == header.getInt(20) && imageCrc == expected, "Invalid firmware image checksum.")
}

private class Package(val bytes: ByteArray) {
    private val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val previous: Int
    val baseCrc: Long
    val description: String
    val digest: String
    val crc: Long

    init {
        verify(bytes.size in DATA_START..MAX_SIZE && bytes.size % SECTOR == 0, "Invalid package size.")
        val version = header.getInt(8)
        val imageCrc = header.getInt(12)
        previous = header.getInt(28)
        baseCrc = header.uint(36)
        val kind = header.getInt(40)
        verify(header.getInt(0) == 0x3241544f && header.getInt(4) == 0x52313948 &&
            header.getInt(16) == 0 && header.getInt(20) == 0x4c320003 && header.getInt(24) == bytes.size &&
            header.getInt(44) == 2 && version in 1..9999 && header.zeroPadding(52) &&
            ((kind == 1 && previous == 0 && baseCrc == 0L) || (kind == 2 && previous in 1..9999)) &&
            header.getInt(48) == rock(bytes, 0, 48), "Invalid Native release header.")
        verify(rock(bytes, SECTOR, bytes.size - SECTOR) == header.getInt(32), "Damaged package checksum.")
        var literals = 0
        for (i in 0 until IMAGE_SIZE / SECTOR) {
            when (sector(bytes, i)) {
                0 -> verify(previous != 0, "Invalid sector map.")
                1 -> literals++
            }
        }
        verify(DATA_START + literals * SECTOR == bytes.size, "Invalid sector map.")
        if (previous == 0) verifyFullImage(bytes, imageCrc)
        val source = if (previous == 0) "Full" else "Delta from %04d · %08X".format(Locale.ROOT, previous, baseCrc)
        description = "$source → Native %04d · %08X · %d bytes".format(Locale.ROOT, version, imageCrc, bytes.size)
        digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(Locale.ROOT, it.toInt() and 255)
        }
        crc = CRC32().apply { update(bytes) }.value
    }
}

private fun describe(status: JSONObject): String {
    val state = if (status.getLong("state") == GOOD) "GOOD" else "TRIAL"
    val upload = listOf("Idle", "Incomplete upload", "Staged for restart")[status.getInt("upload_state")]
    return "Native %04d · %08X · %s · slot %c · installation %d · %s".format(
        Locale.ROOT, status.getLong("firmware_version"), status.getLong("firmware_crc"),
        state, "AB"[status.getInt("slot")], status.getLong("installation_id"), upload
    )
}

/** Session API only. No command installs or restarts the player. */
internal class Updater {
    private var selected: Package? = null
    private var next: Int? = null
    private val prefix = CRC32()

    fun reset() {
        selected = null
        next = null
        prefix.reset()
    }

    fun run(player: Player, data: JSONObject): JSONObject {
        val command = data.optString("command")
        when (command) {
            "status" -> return obj("message" to describe(player.call("GET_OTA_STATUS")))
            "check" -> {
                reset()
                val encoded = data.opt("packet") as? String ?: throw UserError("Choose a Native IMG file.")
                verify(encoded.length <= 4 * ((MAX_SIZE + 2) / 3) && encoded.length % 4 == 0, "Choose a Native IMG file.")
                val packet = try {
                    Package(Base64.getDecoder().decode(encoded))
                } catch (_: IllegalArgumentException) {
                    throw UserError("Could not read the file.")
                }
                selected = packet
                return obj("message" to packet.description, "digest" to packet.digest)
            }
            "cancel" -> if (data.opt("confirm") == "cancel") {
                reset()
                player.call("OTA_CANCEL")
                return obj("message" to "Update cancelled. No installation pending over Bluetooth.")
            }
        }
        val packet = selected
        if (packet == null || data.opt("confirm") != packet.digest || command !in listOf("send", "block"))
            throw UserError("Check the package and confirm the upload first.")
        // Consume authorization before a write. Any failed continuation requires explicit Send/resume.
        val expected = next
        next = null
        val size = packet.bytes.size
        val offset: Int
        if (command == "block") {
            if (expected == null || data.opt("offset").asInteger() != expected.toLong())
                throw UserError("Check the upload position before resuming.")
            offset = minOf(size, expected + BLOCK)
            val block = packet.bytes.copyOfRange(expected, offset)
            val result = player.call("OTA_DATA", expected, block)
            prefix.update(block)
            verify(result.getLong("offset") == offset.toLong() && result.getLong("crc") == prefix.value,
                "Upload position or checksum mismatch. Transfer stopped.")
        } else {
            val result = begin(player, packet)
            offset = result.getInt("offset")
            verify(offset in 0..size, "Invalid resume position.")
            prefix.reset()
            prefix.update(packet.bytes, 0, offset)
            verify(prefix.value == result.getLong("crc"), "Invalid prefix checksum.")
        }
        verify(packet === selected, "Connection or card changed. Check the package again.")
        if (offset < size) {
            next = offset
            return obj("offset" to offset, "total" to size, "message" to "Verified $offset of $size bytes")
        }
        verify(player.call("GET_OTA_STATUS").getInt("upload_state") == 2, "Staging not confirmed. Check player status.")
        reset()
        return obj("message" to "Verified and staged. Restart the player separately to install.")
    }

    private fun begin(player: Player, packet: Package): JSONObject {
        val status = player.call("GET_OTA_STATUS")
        verify(status.getLong("state") == GOOD, "Confirm the current installation before uploading.")
        if (packet.previous != 0) {
            verify(status.getInt("firmware_version") == packet.previous && status.getLong("firmware_crc") == packet.baseCrc,
                "This delta requires a different firmware version or checksum.")
        }
        val state = player.call("GET_STATE")
        verify(state.getInt("playback") == 0 && state.getInt("library_stage") !in Api.rebuildStages,
            "Stop playback and finish the library rebuild before uploading.")
        verify(packet === selected, "Connection or card changed. Check the package again.")
        return player.call("OTA_BEGIN", packet.bytes.size, packet.crc)
    }
}

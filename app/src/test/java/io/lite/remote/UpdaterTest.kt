package io.lite.remote

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32

/** Synthetic package vectors from remote/tests/test_updater.py. Never connects to a device. */
class UpdaterTest {
    @get:Rule val folder = TemporaryFolder()

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val full = bytes(
        "4f54413248393152070000008da4fb98000000000300324c0018000000000000" +
            "80499b09000000000100000002000000056732fc"
    ).copyOf(512) + byteArrayOf(0xa5.toByte()) + ByteArray(4607) { 0xaa.toByte() } +
        bytes("4c4e41310200000004020000010000000100020378bd1173000002030400000004000000").copyOf(512) +
        "1234".toByteArray().copyOf(512)
    private val delta = bytes(
        "4f54413248393152070000008da4fb98000000000300324c0026000005000000" +
            "368ad6ab3ba0f7ff02000000020000001e70a77c"
    ).copyOf(512) + bytes("555501").copyOf(4608) + ByteArray(4608) { it.toByte() }

    private inner class Peer : PlayerLink {
        override lateinit var event: (ByteArray) -> Unit
        override val orderUncertain = false
        override fun sync() = Unit
        override fun poll() = Unit
        override fun close() = Unit
        val commands = mutableListOf<Int>()
        var trial = false
        var state = 0
        var rebuilding = false
        var installedCrc = 0xfff7a03bL
        var offset = 0
        var staged = false
        var wrongOffset = false
        var wrongCrc = false
        var dropLast = false

        override fun exchange(raw: ByteArray): ByteArray {
            val command = raw[0].toInt()
            commands.add(command)
            val reply = byteArrayOf(raw[0], 0)
            fun int(v: Long) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()
            val version = int(5)
            val actual = int(installedCrc)
            return reply + when (command) {
                1 -> int(123) + version + bytes("0100") + actual
                2 -> ByteArray(25).apply {
                    this[0] = state.toByte()
                    this[23] = if (rebuilding) 1 else 0
                }
                18 -> ByteArray(50)
                20 -> int(0)
                0x35 -> byteArrayOf(0)
                0x3a -> raw.copyOfRange(1, 5)
                40 -> version + actual + int(if (trial) 0x54524941 else 0x474f4f44) +
                    byteArrayOf(1) + int(345) + byteArrayOf(if (staged) 2 else 0)
                41, 42 -> {
                    val request = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                    if (command == 41) {
                        assertEquals(delta.size, request.getInt(1))
                        assertEquals(0x9c3688af.toInt(), request.getInt(5))
                    } else {
                        assertEquals(offset, request.getInt(1))
                        val length = minOf(8192, delta.size - offset)
                        assertEquals(length, request.getInt(5))
                        assertArrayEquals(delta.copyOfRange(offset, offset + length), raw.copyOfRange(9, raw.size))
                        offset += length
                        staged = offset == delta.size
                        if (staged && dropLast) throw SocketTimeoutException()
                    }
                    val crc = CRC32().apply { update(delta, 0, offset) }.value
                    int(if (wrongOffset) 0xffffffffL else offset.toLong()) + int(if (wrongCrc) 1L else crc)
                }
                43 -> { staged = false; offset = 0; byteArrayOf() }
                else -> throw AssertionError("Unexpected command $command")
            }
        }
    }

    private val peer = Peer()
    private val session by lazy { Session({ peer }, folder.root) }
    private var version = -1L
    private fun connect() {
        val result = session.request(obj("action" to "connect", "mode" to "bluetooth"))
        assertFalse(result.optString("error"), result.has("error"))
        version = result.getLong("version")
        peer.commands.clear()
    }

    private fun ota(command: String, confirm: String? = null, offset: Int? = null, packet: ByteArray? = null): JSONObject =
        session.request(obj("action" to "ota", "version" to version, "command" to command,
            "confirm" to confirm, "offset" to offset, "packet" to packet?.let { Base64.getEncoder().encodeToString(it) }))

    private fun checked() = ota("check", packet = delta).getString("digest")

    @Test fun fullImageChecksumsAndDamagedSelection() {
        connect()
        val result = ota("check", packet = full)
        assertEquals("Full → Native 0007 · 98FBA48D · 6144 bytes", result.getString("message"))
        val digest = result.getString("digest")
        assertEquals("8822d10b8da08eed5fbb0e7b63b4d1c461cc8ff812f3f3a259bbf274035aee26", digest)
        assertTrue(ota("send", "wrong").has("error"))
        for (invalid in listOf(ByteArray(5120), full.copyOf(full.size - 1), full.clone().apply { this[60] = 1 },
            full.clone().apply { this[512] = 0 }, full.clone().apply { this[lastIndex] = 1 })) {
            assertTrue(ota("check", packet = invalid).has("error"))
        }
        assertTrue(ota("send", digest).has("error"))
        assertTrue(ota("cancel").has("error"))
        assertTrue(peer.commands.isEmpty())
    }

    @Test fun refusesWrongBaseTrialPlaybackAndRebuilding() {
        peer.installedCrc = 1
        connect()
        assertTrue(ota("send", checked()).has("error"))
        assertEquals(listOf(40), peer.commands)
        session.disconnect()
        peer.installedCrc = 0xfff7a03bL
        connect()
        val digest = checked()
        peer.trial = true
        assertTrue(ota("send", digest).has("error"))
        peer.trial = false
        for (state in 1..2) {
            peer.state = state
            assertTrue(ota("send", digest).has("error"))
        }
        peer.state = 0
        peer.rebuilding = true
        assertTrue(ota("send", digest).has("error"))
        assertFalse(41 in peer.commands)
    }

    @Test fun checkedDeltaResumesAndStagesWithoutRestarting() {
        connect()
        val digest = checked()
        assertEquals("9e3263ab4cfa872268b655eb057ba39456f1316d54c3aa9e49d32638e26f3984", digest)
        peer.offset = 1234
        assertEquals(1234, ota("send", digest).getInt("offset"))
        assertEquals(9426, ota("block", digest, 1234).getInt("offset"))
        assertTrue(ota("block", digest, 9426).getString("message").contains("staged"))
        assertEquals(listOf(40, 2, 41, 42, 42, 40), peer.commands)
        assertTrue(ota("status").getString("message").contains("Staged"))
        assertTrue(ota("send", digest).has("error"))
        assertFalse(ota("cancel", "cancel").has("error"))
        assertFalse(peer.staged)
    }

    @Test fun corruptProgressAndStaleBlocksCannotWriteAgain() {
        connect()
        val digest = checked()
        peer.wrongOffset = true
        assertTrue(ota("send", digest).has("error"))
        peer.wrongOffset = false
        peer.wrongCrc = true
        assertTrue(ota("send", digest).has("error"))
        peer.wrongCrc = false
        assertEquals(0, ota("send", digest).getInt("offset"))
        peer.wrongCrc = true
        assertTrue(ota("block", digest, 0).has("error"))
        peer.wrongCrc = false
        assertTrue(ota("block", digest, 8192).has("error"))
        assertEquals(8192, ota("send", digest).getInt("offset"))
        assertTrue(ota("block", digest, 0).has("error"))
        assertTrue(ota("block", digest, 8192).has("error"))
        assertEquals(1, peer.commands.count { it == 42 })
    }

    @Test fun finalTimeoutRequiresNewCheckAndExplicitResume() {
        connect()
        val digest = checked()
        peer.dropLast = true
        ota("send", digest)
        ota("block", digest, 0)
        assertTrue(ota("block", digest, 8192).isNull("mode"))
        assertTrue(peer.staged)
        connect()
        assertTrue(ota("send", digest).has("error"))
        assertFalse(ota("send", checked()).has("error"))
        assertEquals(listOf(40, 2, 41, 40), peer.commands)
    }
}

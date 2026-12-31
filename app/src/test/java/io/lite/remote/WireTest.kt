package io.lite.remote

import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

/** Spec vectors plus a deterministic byte stream. No wall-clock waits, radio or simulator. */
class WireTest {
    private val rx = "ff01003c000af000005a".hexToByteArray()
    private val tx = "ff01001a000a70000030".hexToByteArray()
    private val token = "0102030405060708".hexToByteArray()
    private val ok = "ok".toByteArray()
    private fun ByteArray.u8(at: Int) = this[at].toInt() and 255
    private fun ByteArray.u16(at: Int) = u8(at) + u8(at + 1) * 256
    private fun short(x: Int) = byteArrayOf(x.toByte(), (x ushr 8).toByte())
    private fun message(data: ByteArray) = short(data.size) + (data.size ushr 16).toByte() + data
    private fun frame(seq: Int, index: Int, data: ByteArray): ByteArray {
        val raw = byteArrayOf(seq.toByte(), index.toByte()) + data.copyOf(54)
        var crc = 65535
        for (byte in raw) {
            var x = (crc ushr 8) xor (byte.toInt() and 255)
            x = x xor (x ushr 4)
            crc = ((crc shl 8) xor (x shl 12) xor (x shl 5) xor x) and 65535
        }
        return rx + raw + short(crc)
    }

    private fun ack(missing: Int = 0, window: Int = 0) = frame(1, 0, ByteArray(3) + short(window) + short(missing))

    private inner class Stream {
        var now = 0L
        var chunk = 37
        var data = byteArrayOf()
        val sent = mutableListOf<ByteArray>()
        val times = mutableListOf<Long>()
        val indices get() = sent.filter { it.u8(10) == 0 }.map { it.u8(12) }
        val windows get() = sent.filter { it.u8(10) == 1 }.map { it.u16(12) to it.u16(14) }
        var reply: (ByteArray) -> Unit = {
            if (it.u8(10) == 3) data += frame(0, 0, byteArrayOf(0, 0, 0, 3) + it.copyOfRange(12, 20))
        }
        val wire = Wire(object : PlayerStream {
            override fun send(bytes: ByteArray) {
                sent += bytes
                times += now
                reply(bytes)
            }

            override fun receive(timeoutNanos: Long): ByteArray? {
                if (data.isEmpty()) {
                    now += timeoutNanos
                    return null
                }
                val count = minOf(data.size, chunk)
                val result = data.copyOf(count)
                data = data.copyOfRange(count, data.size)
                return result
            }

            override fun close() = Unit
        }, { now }, { now += it }, { token })
    }

    @Test fun syncAndPauseMatchReferenceBytes() = with(Stream()) {
        chunk = 1
        reply = {}
        data = rx + "000000000003".hexToByteArray() + token + ByteArray(42) + byteArrayOf(0x0d, 0x55)
        wire.sync()
        assertArrayEquals(tx + byteArrayOf(3, 0) + token + ByteArray(12) + byteArrayOf(0x4b, 0x76), sent.single())
        for (seq in 1..14) {
            data = frame(seq, 0, message(ok))
            assertArrayEquals(ok, wire.exchange(byteArrayOf(1)))
        }
        data = rx + "0f000200000700".hexToByteArray() + ByteArray(49) + "3687".hexToByteArray()
        assertArrayEquals(byteArrayOf(7, 0), wire.exchange(byteArrayOf(7)))
        assertArrayEquals(tx + "000f0001000007".hexToByteArray() + ByteArray(15) + "c2ef".hexToByteArray(), sent.last())
        assertTrue(times.zipWithNext().all { (a, b) -> b - a >= 3_000_000L })
    }

    @Test fun syncIgnoresStaleEventsInvalidTokensPaddingAndCrc() {
        with(Stream()) {
            wire.event = { fail("Event before SYNC") }
            val echo = byteArrayOf(0, 0, 0, 3) + token
            data = "old".toByteArray() + frame(0, 0, message(byteArrayOf(-124, 1))) +
                frame(0, 0, byteArrayOf(0, 0, 0, 3)) + frame(0, 0, echo + 1) +
                frame(0, 0, echo).apply { this[67] = 0 }
            reply = {}
            assertThrows(SocketTimeoutException::class.java) { wire.sync() }
            assertEquals(500_000_000L, now)
            assertEquals(1L, wire.stats["crc_errors"])
            assertEquals(3L, wire.stats["sync_ignored"])
            assertThrows(IllegalStateException::class.java) { wire.exchange(byteArrayOf(1)) }
        }
    }

    @Test fun embeddedHeaderAndSplitEventBetweenCommands() = with(Stream()) {
        wire.sync()
        chunk = 4096
        val event = frame(0, 0, message(byteArrayOf(-124, 0)))
        val answer = byteArrayOf(-1, 4) + rx + tx + ByteArray(5)
        val events = mutableListOf<ByteArray>()
        wire.event = { events += it }
        data = "notice".toByteArray() + frame(2, 0, message(ok)) + frame(1, 0, message(answer)) + event.copyOf(20)
        assertArrayEquals(answer, wire.exchange(byteArrayOf(1)))
        val time = now
        wire.poll()
        assertTrue(events.isEmpty())
        data += event.copyOfRange(20, event.size) + frame(0, 0, ByteArray(54))
        wire.poll()
        assertArrayEquals(byteArrayOf(-124, 0), events.single())
        assertEquals(time, now)
    }

    @Test fun interleavedEventsAndCheckedRepliesPreserveOrdering() = with(Stream()) {
        wire.sync()
        val event = frame(0, 0, message(byteArrayOf(-124, 3)))
        wire.event = {
            assertThrows(IllegalStateException::class.java) { wire.sync() }
            assertThrows(IllegalStateException::class.java) { wire.exchange(byteArrayOf(1)) }
        }
        data = event
        reply = { if (it.u8(10) == 2) data += frame(1, 0, message(ok)) }
        assertArrayEquals(ok, wire.exchange(byteArrayOf(15, 0)))
        assertTrue(wire.orderUncertain)
        assertEquals(listOf(0), indices)
        data = event + frame(2, 0, message(ok))
        wire.exchange(byteArrayOf(2))
        assertFalse(wire.orderUncertain)
        val long = message(ByteArray(60))
        data = frame(3, 0, long.copyOf(54)) + event + frame(3, 1, long.copyOfRange(54, long.size))
        wire.exchange(byteArrayOf(3))
        assertTrue(wire.orderUncertain)
    }

    @Test fun commandAndReplyTimeoutRequireNewSyncWithoutReplaying() = with(Stream()) {
        wire.sync()
        assertThrows(SocketTimeoutException::class.java) { wire.exchange(byteArrayOf(7)) }
        assertEquals(listOf(3, 0, 2, 2, 2), sent.map { it.u8(10) })
        assertEquals(2_500_000_000L, now - times[1])
        assertThrows(IllegalStateException::class.java) { wire.exchange(byteArrayOf(7)) }
        wire.sync()
        data += frame(1, 1, ok)
        assertThrows(SocketTimeoutException::class.java) { wire.exchange(byteArrayOf(1)) }
        assertEquals(listOf(0 to 1, 0 to 1, 0 to 1), windows)
        assertEquals(listOf(0, 0), indices)
    }

    @Test fun commandWindowsRepairAfterWrapAndLimitDuplicateAcks() {
        with(Stream()) {
            wire.sync()
            val request = ByteArray(5100) { (it % 255).toByte() }
            repeat(16) { data += ack(window = it) }
            data += ack(1, 16) + frame(1, 0, message(ok))
            assertArrayEquals(ok, wire.exchange(request))
            assertArrayEquals(sent[257], sent.last())
            assertArrayEquals(request.copyOfRange(256 * 19 - 3, 257 * 19 - 3), sent.last().copyOfRange(13, 32))
        }
        with(Stream()) {
            wire.sync()
            reply = { if (it.u8(10) == 2) data += ack(2) }
            repeat(4) { data += ack(2) }
            assertThrows(SocketTimeoutException::class.java) { wire.exchange(ByteArray(17)) }
            assertEquals(listOf(0, 1, 1, 1, 1), indices)
            assertEquals(2L, wire.stats["checks"])
        }
        with(Stream()) {
            wire.sync()
            reply = { if (it.u8(10) == 2) data += ack() + ack() + frame(1, 0, message(ok)) }
            assertArrayEquals(ok, wire.exchange(ByteArray(302)))
            assertEquals((0..16).toList(), indices)
        }
    }

    @Test fun sequenceWrapAndRequestLength() {
        with(Stream()) {
            wire.sync()
            repeat(256) {
                val seq = it % 255 + 1
                data = frame(seq, 0, message(ok))
                assertArrayEquals(ok, wire.exchange(byteArrayOf(1)))
                assertEquals(seq, sent.last().u8(11))
            }
            assertThrows(IllegalArgumentException::class.java) { wire.exchange(byteArrayOf()) }
            assertThrows(IllegalArgumentException::class.java) { wire.exchange(ByteArray(Wire.MAX + 1)) }
            assertThrows(SocketTimeoutException::class.java) { wire.exchange(ByteArray(Wire.MAX)) }
            assertArrayEquals(byteArrayOf(-1, -1, -1), sent[257].copyOfRange(13, 16))
        }
    }

    @Test fun malformedAcknowledgmentPaddingAndEvent() {
        for (bad in listOf(ack(2), ack(), frame(1, 0, ByteArray(5) + byteArrayOf(1, 0, 1)),
            frame(1, 0, message(ok) + 1), frame(0, 0, message(ByteArray(52))))) {
            with(Stream()) {
                wire.sync()
                data = bad
                assertThrows(ProtocolError::class.java) { wire.exchange(byteArrayOf(7)) }
                assertThrows(IllegalStateException::class.java) { wire.poll() }
            }
        }
    }

    private fun transfer(size: Int, vararg lost: Int) = with(Stream()) {
        wire.sync()
        val payload = ByteArray(size) { (it % 255).toByte() }
        if (size > 256 * 54) payload.fill(0, 256 * 54 - 3, 256 * 54)
        val bytes = message(payload)
        val missing = lost.toMutableSet()
        reply = { packet ->
            val page = packet.u8(10) == 1
            val window = if (page) packet.u16(12) else 0
            val mask = if (page) packet.u16(14) else (1 shl minOf(16, (size + 56) / 54)) - 1
            for (bit in 0..15) if (mask and (1 shl bit) != 0) {
                val i = window * 16 + bit
                val next = frame(1, i, bytes.copyOfRange(i * 54, minOf(bytes.size, (i + 1) * 54)))
                if (missing.remove(i)) {
                    next[67] = (next.u8(67) xor 1).toByte()
                    data += next
                } else data += next + next
            }
        }
        assertArrayEquals(payload, wire.exchange(byteArrayOf(4)))
        assertEquals(lost.size.toLong(), wire.stats["crc_errors"])
        assertEquals(listOf(0), indices)
        windows
    }

    @Test fun selectiveRepairLookaheadAndIndexWrap() {
        assertEquals(listOf(0 to 1, 0 to 0x8010), transfer(861, 0, 4, 15))
        assertEquals(listOf(1 to 65535, 0 to 32768, 2 to 3), transfer(1800, 15))
        assertEquals(listOf(0 to 4096, 1 to 1), transfer(862, 12))
        assertTrue((16 to 0x25) in transfer(18000, 256, 258, 261))
    }

    @Test fun partialProgressDoesNotResetWindowBudget() = with(Stream()) {
        wire.sync()
        val bytes = message(ByteArray(250))
        data = frame(1, 1, bytes.copyOfRange(54, 108))
        val parts = listOf(0, 2, 3).iterator()
        reply = {
            if (it.u8(10) == 1) {
                val i = parts.next()
                data += frame(1, i, bytes.copyOfRange(54 * i, 54 * i + 54))
            }
        }
        assertThrows(SocketTimeoutException::class.java) { wire.exchange(byteArrayOf(4)) }
        assertEquals(listOf(0 to 1, 0 to 0x1c, 0 to 0x18), windows)
    }
}

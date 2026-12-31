package io.lite.remote

import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

internal class ProtocolError(message: String) : IOException(message)

internal interface PlayerStream : Closeable {
    val trace: ConnectionTrace? get() = null
    fun send(bytes: ByteArray)

    /** Return a nonempty chunk, null on timeout, or throw on disconnect. Zero means poll. */
    fun receive(timeoutNanos: Long): ByteArray?
}

internal interface PlayerLink : Closeable {
    val trace: ConnectionTrace? get() = null
    fun sync()
    fun exchange(raw: ByteArray): ByteArray
    fun poll()
    var event: (ByteArray) -> Unit
    val orderUncertain: Boolean
    val stats: Map<String, Long> get() = emptyMap()
}

private const val COMMAND = 0
private const val WINDOW = 1
private const val CHECK = 2
private const val SYNC = 3
private const val TIMEOUT = 500_000_000L
private val TX = byteArrayOf(-1, 1, 0, 26, 0, 10, 112, 0, 0, 48)
private val RX = byteArrayOf(-1, 1, 0, 60, 0, 10, -16, 0, 0, 90)

private fun ByteArray.u8(at: Int) = this[at].toInt() and 255
private fun ByteArray.u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
private fun ByteArray.length24() = u16(0) or (u8(2) shl 16)
private fun le16(n: Int) = byteArrayOf(n.toByte(), (n ushr 8).toByte())
private fun mask(count: Int) = (1 shl minOf(count, 16)) - 1

private fun ByteArray.checkPadding(from: Int) {
    for (i in from until size) if (this[i] != 0.toByte()) throw ProtocolError("Nonzero final padding")
}

// CRC-16/CCITT-FALSE covers the frame body and its zero padding, excluding the GAIA header.
private fun ByteArray.checksum(): Int {
    var crc = 0xffff
    for (i in 10 until size - 2) {
        crc = crc xor (u8(i) shl 8)
        repeat(8) { crc = (crc shl 1) xor if (crc and 0x8000 != 0) 0x1021 else 0 }
    }
    return crc and 0xffff
}

/** Player API v1 transport. All operations except close run on the single session worker. */
internal class Wire(
    private val stream: PlayerStream,
    private val clock: () -> Long = System::nanoTime,
    private val delay: (Long) -> Unit = TimeUnit.NANOSECONDS::sleep,
    private val token: () -> ByteArray = { ByteArray(8).also { SecureRandom().nextBytes(it) } }
) : PlayerLink {
    companion object {
        const val MAX = 0xffffff
    }

    override val trace get() = stream.trace
    override var event: (ByteArray) -> Unit = {}
    override var orderUncertain = false
        private set
    private val counters = mutableMapOf<String, Long>()
    override val stats: Map<String, Long> get() = counters
    private fun add(key: String, n: Int = 1) { counters[key] = (counters[key] ?: 0L) + n }

    private var seq = -1
    private var busy = false
    private var lastSend: Long? = null
    private var chunk = byteArrayOf()
    private var cursor = 0
    private val frame = ByteArray(68)
    private var used = 0
    private data class Fragment(val index: Int, val data: ByteArray)

    override fun close() = stream.close()

    private fun send(kind: Int, body: ByteArray) {
        val packet = ByteArray(34)
        TX.copyInto(packet)
        packet[10] = kind.toByte()
        packet[11] = seq.toByte()
        body.copyInto(packet, 12)
        le16(packet.checksum()).copyInto(packet, 32)
        // Leave time for one UART packet, even when repairing several fragments.
        lastSend?.let {
            val wait = 3_000_000L - (clock() - it)
            if (wait > 0) delay(wait)
        }
        lastSend = clock()
        stream.send(packet)
        add("tx")
    }

    /** Keep partial frames across deadlines. Binary payloads may contain complete headers. */
    private fun receive(deadline: Long, poll: Boolean = false): Fragment? {
        while (true) {
            val remaining = deadline - clock()
            if (remaining <= 0) return null
            if (cursor == chunk.size) {
                chunk = stream.receive(if (poll) 0 else remaining) ?: return null
                if (chunk.isEmpty()) throw IOException("SPP disconnected")
                cursor = 0
            }
            while (cursor < chunk.size && used < RX.size) {
                // Only the first byte of this header is FF.
                val b = chunk[cursor++]
                used = when (b) {
                    RX[used] -> used + 1
                    RX[0] -> 1
                    else -> 0
                }
            }
            if (used < RX.size) continue
            val n = minOf(frame.size - used, chunk.size - cursor)
            chunk.copyInto(frame, used, cursor, cursor + n)
            used += n
            cursor += n
            if (used < frame.size) continue
            used = 0
            add("rx")
            if (frame.checksum() != frame.u16(66)) {
                add("crc_errors")
                continue
            }
            val sequence = frame.u8(10)
            val index = frame.u8(11)
            val data = frame.copyOfRange(12, 66)
            if (sequence == seq) return Fragment(index, data)
            if (seq == 0) add("sync_ignored")
            if (sequence == 0 && seq > 0 && index == 0 && data.length24() != 0) {
                val end = 3 + data.length24()
                if (end > data.size) throw ProtocolError("Event exceeds one fragment")
                data.checkPadding(end)
                event(data.copyOfRange(3, end))
                add("events")
            }
        }
    }

    override fun sync() {
        check(!busy) { "Request pending" }
        seq = 0
        orderUncertain = false
        cursor = chunk.size
        used = 0
        val nonce = token()
        val echo = (byteArrayOf(0, 0, 0, SYNC.toByte()) + nonce).copyOf(54)
        send(SYNC, nonce)
        val deadline = clock() + TIMEOUT
        while (true) {
            val reply = receive(deadline) ?: throw SocketTimeoutException("Player SYNC timed out")
            if (reply.index == 0 && reply.data.contentEquals(echo)) break
            add("sync_ignored")
        }
        seq = 1
    }

    override fun poll() {
        check(!busy && seq > 0) { "No idle synchronized connection" }
        busy = true
        try {
            val deadline = clock() + 10_000_000L
            while (receive(deadline, poll = true) != null) { /* discard stale replies */ }
        } finally {
            busy = false
        }
    }

    override fun exchange(raw: ByteArray): ByteArray {
        check(!busy && seq > 0) { "No idle synchronized connection" }
        require(raw.size in 1..MAX) { "Invalid request length" }
        busy = true
        try {
            val checks = stats["checks"]
            val before = stats["events"]
            val first = command(raw)
            val started = stats["events"]
            val result = response(first)
            // A CHECK can replay a response that predates an event already received.
            orderUncertain = (stats["checks"] != checks && started != before) || stats["events"] != started
            seq = seq % 255 + 1
            add("sent_bytes", raw.size)
            add("received_bytes", result.size)
            return result
        } catch (error: Throwable) {
            seq = -1 // Outcome unknown. Never send another command without a fresh SYNC.
            throw error
        } finally {
            busy = false
        }
    }

    private fun command(request: ByteArray): Fragment {
        val count = (request.size + 3 + 18) / 19
        windows@ for (base in 0 until count step 16) {
            val final = base + 16 >= count
            val window = base / 16
            val all = mask(count - base)
            var pending = all
            var attempts = 0
            var checked = false
            val repaired = mutableSetOf<Int>()
            var lastMask = -1
            fun recovery() {
                if (attempts++ == 3) {
                    trace?.record("timeout waiting=command_reply window=$window")
                    throw SocketTimeoutException("Command window $window, outcome unknown")
                }
            }
            while (true) {
                for (bit in 0..15) if (pending and (1 shl bit) != 0) {
                    val i = base + bit
                    val body = ByteArray(20)
                    body[0] = i.toByte()
                    if (i == 0) {
                        le16(request.size).copyInto(body, 1)
                        body[3] = (request.size ushr 16).toByte()
                    }
                    val offset = i * 19 - 3
                    request.copyInto(body, if (i == 0) 4 else 1, maxOf(0, offset), minOf(request.size, offset + 19))
                    send(COMMAND, body)
                }
                val deadline = clock() + if (final && !checked) 2 * TIMEOUT else TIMEOUT
                while (true) {
                    val next = receive(deadline)
                    if (next == null) {
                        recovery()
                        send(CHECK, le16(window))
                        add("checks")
                        pending = 0
                        checked = true
                        break
                    }
                    if (next.index >= 16) continue
                    val data = next.data
                    if (next.index != 0 || data.length24() != 0) {
                        if (final) return next
                        continue
                    }
                    if (data.u16(3) != window) continue
                    data.checkPadding(7)
                    val missing = data.u16(5)
                    if (missing and all.inv() != 0 || (missing == 0 && final)) throw ProtocolError("Invalid ACK mask")
                    if (missing == 0) continue@windows
                    // Duplicate ACKs describe the same gap until confirmed by another CHECK.
                    if (missing in repaired && (!checked || missing != lastMask)) continue
                    if (!checked) recovery()
                    add("resent", missing.countOneBits())
                    repaired.add(missing)
                    lastMask = missing
                    pending = missing
                    checked = false
                    break
                }
            }
        }
        throw ProtocolError("Missing response")
    }

    private fun response(first: Fragment): ByteArray {
        val ready = mutableMapOf<Int, ByteArray>()
        var result = byteArrayOf()
        var count = 0
        var base = 0
        var highest = 0
        var attempts = 0
        var deadline = clock() + TIMEOUT
        var fragment = first
        fun window(start: Int, bits: Int) {
            send(WINDOW, le16(start / 16) + le16(bits))
            deadline = clock() + TIMEOUT
        }
        while (true) {
            // Fragment indices wrap at 256. At most two absolute windows can be active.
            val i = base + ((fragment.index - base) and 255)
            val data = fragment.data
            if ((i != 0 || data.length24() != 0) && i < highest + 16 && (count == 0 || i < count) && i !in ready) {
                ready[i] = data
                deadline = clock() + TIMEOUT
                if (i == 0) {
                    result = ByteArray(data.length24())
                    count = (result.size + 3 + 53) / 54
                }
                while (count != 0) {
                    val end = minOf(base + 16, count)
                    if (base == highest && end < count &&
                        (base..maxOf(base + 12, ready.keys.maxOrNull() ?: base)).all { it in ready }) {
                        highest += 16
                        window(highest, mask(count - highest))
                    }
                    if ((base until end).any { it !in ready }) break
                    for (n in base until end) {
                        val part = ready.remove(n)!!
                        val offset = n * 54 - 3
                        val used = minOf(54, result.size - offset)
                        part.checkPadding(used)
                        part.copyInto(result, maxOf(0, offset), if (n == 0) 3 else 0, used)
                    }
                    attempts = 0
                    base += 16
                    if (base >= count) return result
                }
            }
            while (true) {
                val next = receive(deadline)
                if (next != null) {
                    fragment = next
                    break
                }
                if (attempts++ == 3) {
                    trace?.record("timeout waiting=response_fragments window=${base / 16}")
                    throw SocketTimeoutException("Response window ${base / 16}, outcome unknown")
                }
                var missing = 0
                for (n in base until minOf(base + 16, maxOf(count, 1))) {
                    if (n !in ready) missing = missing or (1 shl (n - base))
                }
                add("requested", missing.countOneBits())
                window(base, missing)
            }
        }
    }
}

package io.lite.remote

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.random.Random

/** Stateful local peer at the raw Player API boundary. No Android or transport dependencies. */
internal class Simulator(private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }) : PlayerLink {
    override var event: (ByteArray) -> Unit = {}
    override val orderUncertain = false
    private val library = DemoLibrary()
    private val random = Random(901)
    private var libraryVersion = 1
    private var stage = 0
    private var nextStage = 0L
    private var poweredOff = false
    private var previousReport = byteArrayOf()
    private var last = clockMs()
    private var now = 0L
    private var bootUtc = 0L
    private var clockSource = 0
    private var idleSince = 0L
    private var deadline = 0L
    private var upload = 0
    private var size = 0
    private var expected = 0
    private var offset = 0
    private val checksum = CRC32()
    private val settings = mutableMapOf(
        "VOLUME" to byteArrayOf(15), "GAIN" to byteArrayOf(0), "OUTPUT" to byteArrayOf(1),
        "SHUFFLE" to byteArrayOf(0), "REPEAT" to byteArrayOf(0), "CHARGING" to byteArrayOf(1),
        "AUTO_POWER_OFF" to byteArrayOf(15), "BUTTONS" to byteArrayOf(4, 11, 3, 12, 9, 0, 10, 0, 1),
        "HOLD_SETTINGS" to ByteArray(6) { 1 }, "PLAYBACK_SETTINGS" to byteArrayOf(3, 10, 0, 10, 1, 10, 0),
        "DAC_MODE" to byteArrayOf(0),
        "LED_SETTINGS" to byteArrayOf(1, 1, 1, 1, 1, 2),
        "STARTUP_SETTINGS" to byteArrayOf(0, 15, 15, -1, 1, 2, 0)
    )
    private var queue = listOf<Int>()
    private var order = listOf<Int>()
    private var cursor = 0
    private var playback = 0
    private var historyCleared = false
    private val historyCursor = LongArray(2)
    private var position = 0
    private val index get() = order.getOrNull(cursor) ?: 0
    private val track get() = queue.getOrNull(index) ?: 0
    private fun setting(key: String, field: Int = 0) = settings.getValue(key)[field].toInt() and 255
    private fun emit(id: Int, body: Packet.() -> Unit) = event(packet { u8(id); body() })

    override fun sync() {
        // Time continues to pass during a disconnect. GET_STATE will report the result.
        if (!poweredOff) tick()
        if (!poweredOff) return
        poweredOff = false
        last = clockMs()
        if (bootUtc != 0L) {
            bootUtc += now / 1000
            clockSource = 1
        }
        now = 0
        idleSince = 0
        deadline = 0
        clearUpload()
        val startup = settings.getValue("STARTUP_SETTINGS")
        val volume = if (startup[0].toInt() == 1) startup[1] else settings.getValue("VOLUME")[0]
        settings.getValue("VOLUME")[0] = minOf(volume, startup[2])
        if (startup[3].toInt() >= 0) settings.getValue("GAIN")[0] = startup[3]
        if (startup[4].toInt() >= 0) settings.getValue("OUTPUT")[0] = startup[4]
        when (startup[5].toInt()) {
            0 -> clearQueue()
            1 -> position = 0
        }
        if (playback == 1 && startup[6].toInt() == 0) playback = 2
    }

    override fun close() { event = {} }
    override fun poll() {
        if (!poweredOff) tick()
        if (poweredOff) throw IOException("Simulator shut down")
    }

    private fun clearQueue() {
        queue = emptyList()
        order = emptyList()
        cursor = 0
        playback = 0
        position = 0
        emit(0x8e) { u32(0, 0) }
    }

    private fun sort(selected: Int) {
        cursor = selected
        val indices = queue.indices.toMutableList()
        if (setting("SHUFFLE") == 1 && indices.isNotEmpty()) {
            indices.removeAt(selected)
            indices.shuffle(random)
            val other = indices.indexOfFirst { queue[it] != queue[selected] }
            if (other > 0) indices.add(0, indices.removeAt(other))
            indices.add(0, selected)
            cursor = 0
        }
        order = indices
        emit(0x8e) { u32(order.size, cursor) }
    }

    private fun select(at: Int, mode: Int, force: Boolean = false) {
        require(at in order.indices)
        val changed = force || at != cursor
        cursor = at
        playback = mode
        position = 0
        if (changed) emit(0x80) { u32(track, cursor) }
        emit(0x81) { u8(playback); u32(position) }
    }

    private fun progress(value: Int) {
        stage = value
        emit(0x8b) { u8(stage); u32(library.folderCount, library.tracks.size, if (stage >= 3) library.tracks.size else 0) }
    }

    private fun tick() {
        val time = clockMs()
        var delta = (time - last).coerceAtLeast(0)
        last = time
        now += delta
        while (stage != 0 && now >= nextStage) {
            if (stage == Api.rebuildStages.last) {
                stage = 0
                libraryVersion++
                clearQueue()
                emit(0x8c) { u32(libraryVersion) }
            } else {
                progress(stage + 1)
                nextStage += 1000
            }
        }
        while (playback == 1) {
            val left = library.durations.getValue(track) - position
            if (delta < left) {
                position += delta.toInt()
                break
            }
            delta -= left
            when {
                setting("REPEAT") == 1 -> select(cursor, 1)
                cursor + 1 < order.size -> select(cursor + 1, 1)
                setting("REPEAT") != 2 -> select(0, 0)
                setting("SHUFFLE") == 1 && setting("PLAYBACK_SETTINGS", 4) == 1 -> {
                    sort(random.nextInt(queue.size))
                    select(0, 1, true)
                }
                else -> select(0, 1)
            }
        }
        val protected = stage != 0 || upload != 0
        if (protected || playback == 1) idleSince = now
        val idle = setting("AUTO_POWER_OFF") * 60_000L
        if (!protected && ((deadline != 0L && now >= deadline) || (idle != 0L && now - idleSince >= idle))) {
            previousReport = byteArrayOf()
            poweredOff = true
        }
    }

    private fun play(args: ByteBuffer) {
        val ids = mutableListOf<Int>()
        repeat(args.int) {
            val first = args.int
            val last = args.int
            require(first in library.tracks && last in library.tracks)
            ids.addAll(if (first <= last) first..last else first downTo last)
        }
        val start = args.int
        require(start in ids.indices)
        settings["SHUFFLE"] = byteArrayOf(args.get())
        settings["REPEAT"] = byteArrayOf(args.get())
        queue = ids
        sort(start)
        select(cursor, 1, true)
    }

    private fun control(name: String, args: ByteBuffer) {
        if (queue.isEmpty()) return
        when (name) {
            "STOP" -> select(cursor, 0)
            "PAUSE", "RESUME" -> {
                if (name == "PAUSE" && playback != 1) return
                playback = if (name == "PAUSE") 2 else 1
                emit(0x81) { u8(playback); u32(position) }
            }
            "NEXT", "PREV" -> {
                val limit = setting("PLAYBACK_SETTINGS") * 1000
                val next = when {
                    name == "NEXT" -> cursor + 1
                    limit > 0 && position > limit -> cursor
                    else -> cursor - 1
                }
                if (next in order.indices || setting("REPEAT") == 2) select(next.mod(order.size), playback)
            }
            "SEEK" -> if (args.int == track && playback != 0) {
                val ms = args.int
                require(ms in 0..library.durations.getValue(track))
                position = ms
                emit(0x81) { u8(playback); u32(position) }
            }
        }
    }

    private fun report(): ByteArray {
        val header = packet { u32(0x314c344e, 1, 1, 0, 0, 0x3159454b, 0) }.copyOf(128)
        val page = packet { u32(0x31474c4a, 1, 1, 0, 4, 5, 0, 0, now.toInt()) }.copyOf(508)
        return header + page + packet { u32(CRC32().apply { update(page) }.value.toInt()) }
    }

    private fun clearUpload() {
        upload = 0
        offset = 0
        checksum.reset()
    }

    private fun update(name: String, args: ByteBuffer): ByteArray? {
        when (name) {
            "OTA_CANCEL" -> { clearUpload(); return byteArrayOf() }
            "OTA_BEGIN" -> {
                val count = args.int
                val crc = args.int
                require(count in 5120..(0x4800 + 10) * 512 && count % 512 == 0)
                if (upload != 0 && (size != count || expected != crc)) return null
                size = count
                expected = crc
                if (upload == 0) upload = 1
            }
            else -> {
                if (upload != 1) return null
                require(args.int == offset)
                val count = args.int
                require(count == args.remaining() && count in 1..size-offset)
                checksum.update(args)
                offset += count
                if (offset == size) {
                    if (expected != checksum.value.toInt()) return null
                    upload = 2
                }
            }
        }
        return packet { u32(offset, checksum.value.toInt()) }
    }

    override fun exchange(raw: ByteArray): ByteArray {
        poll()
        val code = raw[0]
        val name = Api.commandName(code.toInt()) ?: return byteArrayOf(code, 1)
        if (!name.startsWith("GET_") && name != "SET_TIME") idleSince = now
        return try {
            val args = ByteBuffer.wrap(raw, 1, raw.size - 1).order(ByteOrder.LITTLE_ENDIAN)
            val body = dispatch(name, args) ?: return byteArrayOf(code, 3)
            byteArrayOf(code, 0) + body
        } catch (_: IllegalArgumentException) {
            byteArrayOf(code, 2)
        }
    }

    private fun dispatch(name: String, args: ByteBuffer): ByteArray? {
        if (name == "GET_TIME") {
            require(!args.hasRemaining())
            val utc = if (bootUtc == 0L) 0L else bootUtc + now / 1000
            return packet { u32(utc.toInt(), bootUtc.toInt()); u8(clockSource) }
        }
        if (name == "SET_TIME") {
            require(args.remaining() == 4)
            val utc = args.int.toLong() and 0xffffffffL
            require(utc in Api.utcRange)
            bootUtc = utc - now / 1000
            clockSource = 2
            return packet { u32(utc.toInt()) }
        }
        if (name == "CLEAR_BATTERY_HISTORY") {
            require(args.remaining() == 4 && args.int == 1)
            if (stage != 0 || upload != 0 || playback == 1) return null
            historyCleared = true
            historyCursor.fill(0)
            return ByteArray(0)
        }
        if (name == "GET_BATTERY_HISTORY_INFO") {
            require(!args.hasRemaining())
            if (!historyCleared) {
                historyCursor[0] = 4
                historyCursor[1] = 6
            }
            return packet {
                u32(4, 0, 1, 0)
                u64(historyCursor[0]); u64(historyCursor[1])
                u32(0, 3, 1100)
            }
        }
        if (name == "GET_BATTERY_HISTORY") {
            require(args.remaining() == 9)
            val ring = args.get().toInt()
            val pos = args.long
            require(ring in 0..1 && pos != 0L)
            if (stage != 0 || upload == 1 || pos != historyCursor[ring]) return null
            val previous = if (ring == 0 && pos == 4L) 2L else pos - 1
            historyCursor[ring] = previous
            return historySector(ring, pos, previous)
        }
        val key = name.drop(4)
        if (key in settings) {
            if (name == "GET_DAC_MODE") require(!args.hasRemaining())
            if (name == "SET_DAC_MODE") require(args.remaining() == 1 && args.get(args.position()).toInt() in 0..2)
            if (name.startsWith("SET_")) {
                val old = settings.getValue(key)
                val value = ByteArray(args.remaining()).also { args.get(it) }
                settings[key] = value
                if (key == "SHUFFLE" && queue.isNotEmpty() && !old.contentEquals(value)) sort(index)
            }
            return settings.getValue(key)
        }
        if (stage != 0 && name in listOf("PLAY", "PLAY_INDEX", "RESUME", "REBUILD_LIBRARY")) return null
        if (name.startsWith("OTA_")) return update(name, args)
        if (name in listOf("REBOOT", "POWER_OFF")) {
            if (stage != 0 || upload == 1) return null
            previousReport = if (name == "REBOOT") report() else byteArrayOf()
            poweredOff = true
            return byteArrayOf()
        }
        return packet {
            when (name) {
                "GET_DEVICE_INFO" -> { u32(0x901d0001.toInt(), 2); u16(1); u32(0x3BEEB830) }
                "GET_STATE" -> {
                    u8(playback)
                    u32(track, position)
                    u8(setting("VOLUME"), setting("GAIN"), setting("OUTPUT"), 0, setting("SHUFFLE"),
                        setting("REPEAT"), 76, 0, setting("CHARGING"), 1)
                    u32(libraryVersion)
                    u8(stage, 0)
                }
                "GET_TRACK_INFO" -> {
                    val count = args.int
                    u32(count)
                    repeat(count) { write(requireNotNull(library.tracks[args.int])) }
                }
                "PLAY" -> play(args)
                "PLAY_INDEX" -> select(args.int, 1)
                "GET_QUEUE" -> {
                    val entries = order.drop(args.int).take(args.int)
                    u32(queue.size, cursor, entries.size)
                    for (at in entries) u32(queue[at])
                }
                "NEXT", "PREV", "PAUSE", "RESUME", "STOP", "SEEK" -> control(name, args)
                "GET_BATTERY" -> u16(19456, 19456, 51200, 51000, -1280, -1280, 2584, 3400, 4000, 3480,
                    12345, 28 * 256, 4160, 65535, 0, 0, 0, 95 * 256, 640, (320 shl 7) or 90, 87 * 256, 30 * 256, 51200, 0x4039, 0x1616)
                "GET_SLEEP", "SET_SLEEP" -> {
                    if (name == "SET_SLEEP") {
                        val seconds = args.int
                        require(seconds in 0..86400)
                        deadline = if (seconds == 0) 0 else now + seconds * 1000L
                    }
                    u32(if (deadline == 0L) 0 else if (deadline <= now) -1 else ((deadline - now + 999) / 1000).toInt())
                }
                "GET_CARD_INFO" -> { u8(2); u64(128L shl 30); u64(63L shl 30) }
                "GET_LIBRARY_INFO" -> u32(libraryVersion, library.tracks.size, library.folderCount, library.payload.size)
                "GET_LIBRARY" -> {
                    val from = args.int
                    val length = args.int
                    val raw = library.payload
                    require(from in raw.indices && length > 0)
                    blob(raw.copyOfRange(from, minOf(from + length, raw.size)))
                }
                "REBUILD_LIBRARY" -> {
                    if (queue.isNotEmpty()) select(cursor, 0)
                    nextStage = now + 1000
                    progress(1)
                }
                "CANCEL_LIBRARY_REBUILD" -> if (stage != 0) progress(0)
                "GET_SYSTEM_INFO" -> { u16(120); u32(512 shl 10, 391 shl 10, 16384); u64(16L shl 30); u64(11L shl 30) }
                "GET_SYSTEM_STATS" -> {
                    u32(now.toInt()); u8(7); u16(120, 0); u8(1, 4, 2, 2, 4, 1, 0); u32(2096, 6500); u8(if (playback == 1) 38 else 0)
                }
                "GET_DIAGNOSTICS" -> blob(when (args.get().toInt()) {
                    0 -> report()
                    1 -> previousReport
                    2 -> byteArrayOf()
                    else -> throw IllegalArgumentException()
                })
                "GET_OTA_STATUS" -> { u32(2, 0x3BEEB830, 0x474f4f44); u8(0); u32(1); u8(upload) }
                else -> throw IllegalArgumentException()
            }
        }
    }
}

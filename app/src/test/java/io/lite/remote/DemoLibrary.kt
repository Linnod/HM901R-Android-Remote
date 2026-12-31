package io.lite.remote

import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream

/** Little-endian packet writer for the simulated peer. */
internal class Packet : ByteArrayOutputStream() {
    fun u8(vararg values: Int) { for (value in values) write(value) }
    fun u16(vararg values: Int) { for (value in values) u8(value, value ushr 8) }
    fun u32(vararg values: Int) { for (value in values) u16(value, value ushr 16) }
    fun u64(value: Long) = u32(value.toInt(), (value ushr 32).toInt())
    fun text(value: String) {
        val bytes = value.toByteArray()
        u16(bytes.size)
        write(bytes)
    }
    fun blob(value: ByteArray) {
        u32(value.size)
        write(value)
    }
}
internal fun packet(build: Packet.() -> Unit) = Packet().apply(build).toByteArray()

/** Synthetic metadata. The simulator never opens the radio or reads song files. */
internal class DemoLibrary {
    val durations = mutableMapOf<Int, Int>()
    val tracks = mutableMapOf<Int, ByteArray>()
    private val folders = listOf(Triple(10, 0, "Albums"), Triple(11, 10, "Blue Hour"), Triple(12, 10, "Север"))
    val folderCount get() = folders.size
    val payload: ByteArray

    init {
        album(11, "Blue Hour", "West Pier", "Jazz",
            "Harbour Lights", "First Tram", "After Rain", "Tidal Pool", "Distant Stars")
        album(12, "Север", "Тихий берег", "Ambient", "Маяк", "За горизонтом", "Иней", "Облака", "Белая ночь")
        album(10, "Sessions", "Linden Trio", "Chamber", "Andante in E")
        album(0, "", "", "", "Field recording")
        val raw = packet {
            u32(folders.size)
            for ((id, parent, name) in folders) { u32(id, parent); text(name) }
            u32(tracks.size)
            for (record in tracks.values) write(record)
        }
        val buffer = ByteArrayOutputStream()
        DeflaterOutputStream(buffer).use { it.write(raw) }
        payload = buffer.toByteArray()
    }

    private fun album(folder: Int, name: String, artist: String, genre: String, vararg titles: String) {
        titles.forEachIndexed { index, title ->
            val id = tracks.size + 1
            val ms = 67000 + (id - 1) * 59413 % 231000
            val bitrate = 728000 + 7900 * id
            durations[id] = ms
            tracks[id] = packet {
                u32(id, folder)
                text((index + 1).toString().padStart(2, '0') + " $title.flac")
                u64(ms.toLong() * bitrate / 8000)
                for (field in listOf(title, artist, name, artist, genre)) text(field)
                u16(2024, 1, index + 1)
                u32(ms)
                u8(1, 1)
                u32(44100)
                u8(16, 2)
                u32(bitrate)
            }
        }
    }
}

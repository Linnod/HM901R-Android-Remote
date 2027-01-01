package io.lite.remote

import java.util.zip.CRC32

internal fun historySector(ring: Int, pos: Long, previous: Long): ByteArray {
    val n = pos.toInt()
    val gap = ring == 0 && n == 4
    val body = packet {
        write((if (ring == 0) "BCT1" else "BHT1").toByteArray())
        u32(1); u64(pos); u64(previous)
        u32(0x3BEEB830); u8(if (ring == 0) 5 else 1, if (gap) 1 else 0); u16(if (gap) 2 else 0)
        if (ring == 0) repeat(5) { i ->
            val index = i + if (gap) 7 else 0
            val seconds = index * 60 + if (n == 1) 0 else 3600
            u32(if (n == 2 && i == 0) 0 else 1798758000 + seconds, seconds * 256 / 45)
            val boundary = when {
                !gap && i == 0 -> 0x4000
                n == 1 && i == 4 -> 0x1000
                else -> 0
            }
            u16(20480 - index * 64, 20120 - index * 60, 51600 - index * 32,
                -1280 + i * 30, -1200, 2720 - index * 8, 65535 - index * 8, 1 or boundary)
        } else {
            u32(1798758000 + (n - 1) * 7200, (n - 1) * 40960)
            u16(if (n <= 2) 0x6060 else 0x2060, if (n <= 2) 3 else 2)
            u16(25500, 25600, 53000, 52800, 30, 40, 3400, 3450 - n * 8, 4000, 3500 - n * 4,
                12000 + n * 40, 28 * 256, 65535, 0, 0, 0, 0, 95 * 256, 640, (320 shl 7) or 90,
                102 * 256 - n, 28 * 256, 53000, 0x4039, 0x1616)
        }
    }.copyOf(508)
    return body + packet { u32(CRC32().apply { update(body) }.value.toInt()) }
}

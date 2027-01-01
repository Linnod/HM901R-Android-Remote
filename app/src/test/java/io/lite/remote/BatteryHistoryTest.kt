package io.lite.remote

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class BatteryHistoryTest {
    private val reader = BatteryHistory()

    private fun decode(ring: Int = 0, pos: ULong = 1uL, edit: ByteBuffer.() -> Unit = {}) =
        historySector(ring, 1, 0).let { bytes ->
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            data.edit()
            data.putInt(508, CRC32().apply { update(bytes, 0, 508) }.value.toInt())
            val reply = Api.response("GET_BATTERY_HISTORY", byteArrayOf(0x38, 0) + bytes)
            reader.decode(reply, 1, ring, pos)
        }

    @Test fun rejectsInconsistentSectorsEvenWithValidCrc() {
        for ((offset, value) in listOf(1 to 72, 3 to '2'.code, 4 to 2, 8 to 2, 16 to 1,
            28 to 0, 28 to 20, 29 to 2, 54 to 3, 55 to 128, 507 to 1)) {
            assertThrows("offset $offset", UserError::class.java) { decode { put(offset, value.toByte()) } }
        }
        for ((offset, value) in listOf(3 to '2'.code, 28 to 2, 41 to 128, 42 to 0, 42 to 16, 43 to 1, 94 to 1)) {
            assertThrows(UserError::class.java) { decode(1) { put(offset, value.toByte()) } }
        }
        assertThrows(UserError::class.java) { decode(pos = 17uL) { putLong(8, 17) } }
        assertThrows(UserError::class.java) { decode(pos = 1uL) { putLong(16, -1) } }
        val page = decode(pos = ULong.MAX_VALUE) {
            putLong(8, -1); putLong(16, -17)
        }
        assertEquals("18446744073709551615", page.get("position"))
        assertEquals("18446744073709551599", page.get("previous"))
        assertEquals(0x3BEEB830, page.getInt("firmware"))
    }

    @Test fun curveAndHealthUseTheSame32ByteHeaderAndAbsoluteClockFields() {
        for ((ring, magic) in listOf("BCT1", "BHT1").withIndex()) {
            val sector = historySector(ring, 1, 0)
            assertEquals(magic, sector.decodeToString(0, 4))
            val raw = ByteBuffer.wrap(sector).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x3BEEB830, raw.getInt(24))
            assertEquals(if (ring == 0) 5 else 1, raw.get(28).toInt())
            assertEquals(1798758000, raw.getInt(32))
            assertEquals(0, raw.getInt(36))
            assertEquals(1798758000, decode(ring).getJSONArray("records").getJSONObject(0).getInt("utc"))
        }
    }

    @Test fun acceptsClockCorrectionsAndUnsignedTimersButRejectsImpossibleDates() {
        for (ring in 0..1) {
            for (utc in listOf(1L, 1577836799L, 4102444800L, 0xffffffffL)) {
                assertThrows(UserError::class.java) { decode(ring) { putInt(32, utc.toInt()) } }
            }
            val point = decode(ring) { putInt(32, 0); putInt(36, -1) }.getJSONArray("records").getJSONObject(0)
            assertEquals(0, point.getInt("utc"))
            assertTrue(point.isNull("ticks"))
            assertEquals(0x4000, point.getInt("flags") and 0x4000)
        }
        val records = decode {
            put(28, 19)
            putInt(32, 4102444799L.toInt()); putInt(36, -2)
            putInt(56, 1577836800); putInt(60, 0)
            putShort(486, 0x4000)
        }.getJSONArray("records")
        assertEquals(19, records.length())
        assertEquals(4102444799L, records.getJSONObject(0).getLong("utc"))
        assertEquals(0xfffffffeL, records.getJSONObject(0).getLong("ticks"))
        assertEquals(0, records.getJSONObject(1).getInt("ticks"))
        assertEquals(0x4000, records.getJSONObject(18).getInt("flags"))
    }
}

package io.lite.remote

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The two backward scans share one INFO snapshot on this connection. */
internal class BatteryHistory {
    private class Cursor(val head: ULong, val window: ULong) {
        var next = head
        var attempts = 0
    }

    private var installation = 0L
    private var cursors: List<Cursor>? = null

    fun clear(player: Player): JSONObject {
        if (player.state.getInt("playback") == 1 || player.state.getInt("library_stage") in Api.rebuildStages)
            throw UserError("Pause playback and wait for any library scan to finish.")
        val ota = player.call("GET_OTA_STATUS")
        if (ota.getInt("upload_state") != 0) throw UserError("Finish the firmware update first.")
        cursors = null
        player.call("CLEAR_BATTERY_HISTORY", ota.getLong("installation_id"))
        return obj("clearing" to true)
    }

    fun start(player: Player): JSONObject {
        cursors = null
        val info = player.call("GET_BATTERY_HISTORY_INFO")
        if (info.getInt("phase") != 4) return info
        installation = info.getLong("installation_id")
        val ota = player.call("GET_OTA_STATUS")
        if (ota.getLong("installation_id") != installation)
            throw UserError("Journal installation changed. Refresh to retry.")
        if (ota.getInt("upload_state") == 1) throw UserError("Finish the firmware upload and refresh history.")
        cursors = listOf(Cursor(info.getString("curve").toULong(), 24528uL),
            Cursor(info.getString("health").toULong(), 8144uL))
        return info
    }

    fun next(player: Player, ring: Int, expected: String): JSONObject {
        val both = cursors
        cursors = null // Only success or a temporary playback refusal keeps this snapshot.
        val cursor = both?.getOrNull(ring)
        if (cursor == null || cursor.next == 0uL || expected != cursor.next.toString())
            throw UserError("History changed. Refresh to retry.")
        fun scanning() = player.state.getInt("library_stage") in Api.rebuildStages
        val playing = player.state.getInt("playback") == 1
        if (scanning()) throw UserError("Wait for the library scan to finish and refresh history.")
        if (cursor.attempts > 0 && !playing) throw UserError("Playback changed. Refresh history to retry.")
        cursor.attempts++
        val response = try {
            player.call("GET_BATTERY_HISTORY", ring, cursor.next)
        } catch (e: Rejected) {
            if (e.status != "ERROR") throw e
            if (playing && player.state.getInt("playback") == 1 && !scanning() && cursor.attempts < 10) {
                cursors = both
                return obj("retryAfterMs" to 25)
            }
            throw UserError("Player busy or page unavailable. Wait for any scan, USB transfer or update to finish, then pull down to refresh.")
        }
        val page = decode(response, installation, ring, cursor.next)
        val previous = page.getString("previous").toULong()
        cursor.next = if (cursor.head - previous < cursor.window) previous else 0uL
        cursor.attempts = 0
        cursors = both
        return page.put("next", cursor.next.toString())
    }

    private fun checkPage(ok: Boolean) {
        if (!ok) throw UserError("Gap in history. Inconsistent page. Refresh to retry.")
    }

    internal fun decode(reply: JSONObject, owner: Long, ring: Int, expected: ULong): JSONObject {
        val data = ByteBuffer.wrap(reply.get("sector") as ByteArray).order(ByteOrder.LITTLE_ENDIAN)
        fun u8() = data.get().toInt() and 255
        fun u16() = data.short.toInt() and 65535
        fun u32() = data.int.toLong() and 0xffffffffL
        val magic = ByteArray(4).also { data.get(it) }.decodeToString()
        checkPage(magic == (if (ring == 0) "BCT1" else "BHT1") && u32() == owner)
        val position = data.long.toULong()
        val previous = data.long.toULong()
        val firmware = u32()
        val count = u8()
        val gap = u8()
        val lost = u16()
        checkPage(position == expected && previous < position && position - previous <= 16uL &&
            count in 1..(if (ring == 0) 19 else 1) && gap <= 1)
        val records = JSONArray()
        repeat(count) {
            val utc = u32()
            checkPage(utc == 0L || utc in Api.utcRange)
            val point = obj("utc" to utc, "ticks" to u32().takeUnless { it == 0xffffffffL })
            if (ring == 0) {
                point.put("rep", u16() / 256.0).put("vf", u16() / 256.0).put("mv", u16() * .078125)
                    .put("ma", data.short * .15625).put("avg", data.short * .15625)
                    .put("remaining", u16() / 2.0).put("qh", u16())
            }
            val flags = u16()
            checkPage(flags < 0x8000 && (flags and 3) != 3)
            point.put("flags", flags)
            if (ring == 1) {
                val reason = u16()
                checkPage(reason in 1..15)
                val gauge = Api.batteryRecord(ByteArray(50).also { data.get(it) })
                point.put("reason", reason).put("raw", gauge).put("values", Api.battery(gauge))
            }
            records.put(point)
        }
        while (data.hasRemaining()) checkPage(u8() == 0)
        return obj("installation" to owner, "ring" to ring, "position" to position.toString(),
            "previous" to previous.toString(), "crc" to reply.getLong("crc"), "firmware" to firmware,
            "gap" to (gap == 1), "lost" to lost, "records" to records)
    }
}

package io.lite.remote

import org.json.JSONObject
import java.io.IOException

internal class UnconfirmedRoute : IOException()

internal data class AudioRoute(val gain: Long, val output: Long)
internal fun JSONObject.audioRoute() = AudioRoute(number("gain", 1), number("output", 3))

internal fun Player.setVolume(data: JSONObject) {
    for (field in listOf("gain", "output")) {
        if (data.has(field) && data.opt(field).asInteger() != state.getLong(field))
            throw UserError("Gain or output changed. Check the volume before adjusting it.")
    }
    call("SET_VOLUME", data.number("volume", 64))
}

/** One UI action, up to two independently confirmed writes. Never replay or undo a write. */
internal fun Player.applyAudio(data: JSONObject, sameSession: () -> Boolean) {
    val base = data.optJSONObject("base")?.audioRoute() ?: throw UserError("Reopen the audio controls.")
    val target = data.audioRoute()
    val changed = "Audio settings changed. Check the actual output, gain and volume before trying again."
    fun matches(expected: AudioRoute) = sameSession() && state.audioRoute() == expected

    fun readBack() {
        try {
            call("GET_STATE")
        } catch (_: Rejected) {
            // Do not publish an unconfirmed route to the volume controls.
            throw UnconfirmedRoute()
        }
        poll()
    }

    if (!matches(base)) throw UserError(changed)
    if (target == base) return
    readBack()
    if (!matches(base)) throw UserError(changed)

    fun write(field: String, expected: AudioRoute) {
        val value = if (field == "gain") expected.gain else expected.output
        val reply = try {
            call("SET_${field.uppercase()}", value)
        } catch (e: Rejected) {
            // Even a refused switch can affect the route, playback or level.
            readBack()
            throw e
        }
        poll()
        val confirmed = reply.getLong(field) == value && matches(expected)
        readBack()
        if (!confirmed || !matches(expected)) throw UserError(changed)
    }

    // Lower gain on the old output. Raise it only on the confirmed new output.
    if (target.gain < base.gain) write("gain", base.copy(gain = target.gain))
    if (target.output != base.output) write("output", target.copy(gain = minOf(base.gain, target.gain)))
    if (target.gain > base.gain) write("gain", target)
}

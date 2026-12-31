package io.lite.remote

import org.json.JSONObject
import java.util.Base64
import java.util.Locale
import kotlin.math.abs

private val settings = setOf("AUTO_POWER_OFF", "BUTTONS", "HOLD_SETTINGS", "PLAYBACK_SETTINGS", "STARTUP_SETTINGS", "LED_SETTINGS")

internal fun Player.settings(data: JSONObject, save: Boolean): JSONObject {
    val name = data.optString("name")
    if (name !in settings) throw UserError("Unknown group of settings.")
    if (!save) return obj("settings" to call("GET_$name"))
    val values = data.optJSONObject("values") ?: throw UserError("Read all settings before saving.")
    return obj("settings" to call("SET_$name", values))
}

internal fun Player.sleepTimer(seconds: Long? = null): JSONObject {
    val timer = if (seconds == null) call("GET_SLEEP") else call("SET_SLEEP", seconds)
    return obj("sleepSeconds" to timer.get("seconds"))
}

internal fun Player.diagnosticReport(source: Long): JSONObject {
    val report = call("GET_DIAGNOSTICS", source).get("data") as ByteArray
    return obj("report" to Base64.getEncoder().encodeToString(report))
}

internal fun Player.batteryGauge(): JSONObject? = try {
    val raw = call("GET_BATTERY")
    if (state.getInt("battery") == 255) null else gauge(raw, lastRequestMs)
} catch (_: Rejected) {
    null
}

private fun gauge(raw: JSONObject, sampled: Long?): JSONObject {
    val values = Api.battery(raw)
    val registers = JSONObject()
    for (key in raw.keys()) registers.put(key, String.format(Locale.ROOT, "%04X", raw.getInt(key) and 65535))
    return obj(
        "sampleMs" to sampled, "rep" to values.get("rep_soc_pct"), "vf" to values.get("vf_soc_pct"),
        "mV" to values.get("voltage_mV"), "mA" to values.get("current_mA"),
        "avgMV" to values.get("avg_voltage_mV"), "avgMA" to values.get("avg_current_mA"),
        "watts" to abs(values.getDouble("current_mA")) * values.getDouble("voltage_mV") / 1e6,
        "remaining" to values.get("remaining_capacity_mAh"), "full" to values.get("full_capacity_mAh"),
        "design" to values.get("design_capacity_mAh"), "fullCapNom" to values.get("nominal_capacity_mAh"),
        "health" to values.get("age_pct"), "cycles" to values.get("cycles"),
        "temperature" to values.get("temperature_C"), "toEmpty" to values.opt("time_to_empty_s"),
        "toFull" to values.opt("time_to_full_s"), "registers" to registers
    )
}

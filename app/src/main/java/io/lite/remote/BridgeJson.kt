package io.lite.remote

import org.json.JSONObject

internal fun obj(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
    for ((key, value) in pairs) put(key, value ?: JSONObject.NULL)
}

internal fun JSONObject.merge(other: JSONObject): JSONObject = apply {
    for (key in other.keys()) put(key, other.get(key))
}

// JSONObject.getLong also accepts numeric strings and truncates decimals.
// Neither is a valid command argument on this boundary.
internal fun Any?.asInteger(): Long? = when (this) {
    is Int -> toLong()
    is Long -> this
    else -> null
}

internal fun JSONObject.number(key: String, maximum: Long): Long =
    opt(key).asInteger()?.takeIf { it in 0L..maximum }
        ?: throw UserError("Choose a whole number from 0 to $maximum.")

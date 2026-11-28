package lol.fucking.phone.tools

import lol.fucking.phone.core.ToolResult
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Thrown by the input readers below for a missing or malformed argument. [ToolRegistry] turns it
 * into an isError result whose text tells Claude what to fix.
 */
internal class BadInput(message: String) : Exception(message)

/** Tiny JSON-schema builder so every tool's inputSchema is valid JSON by construction. */
internal object Schema {
    fun obj(vararg properties: Pair<String, JSONObject>, required: List<String> = emptyList()): String {
        val props = JSONObject()
        for ((key, value) in properties) props.put(key, value)
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", props)
            .put("additionalProperties", false)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required))
        return schema.toString()
    }

    fun string(description: String, enum: List<String>? = null): JSONObject =
        JSONObject().put("type", "string").put("description", description).apply {
            if (enum != null) put("enum", JSONArray(enum))
        }

    fun integer(description: String, minimum: Int? = null, maximum: Int? = null): JSONObject =
        JSONObject().put("type", "integer").put("description", description).apply {
            if (minimum != null) put("minimum", minimum)
            if (maximum != null) put("maximum", maximum)
        }

    fun boolean(description: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", description)

    fun stringArray(description: String, enum: List<String>? = null): JSONObject {
        val items = JSONObject().put("type", "string")
        if (enum != null) items.put("enum", JSONArray(enum))
        return JSONObject().put("type", "array").put("description", description).put("items", items)
    }
}

// ---- Input readers. Lenient about types (models sometimes send "5" for 5), strict about meaning. ----

/** Trimmed non-empty string value, or null when absent, null or blank. */
internal fun JSONObject.str(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val value = opt(key)?.toString()?.trim() ?: return null
    return value.ifEmpty { null }
}

internal fun JSONObject.requireStr(key: String): String =
    str(key) ?: throw BadInput("Missing required \"$key\".")

/** Integer value (accepts numbers and numeric strings, rounds decimals), or null when absent. */
internal fun JSONObject.int(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val d = when (val v = opt(key)) {
        null -> return null
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull() ?: throw BadInput("\"$key\" must be a number, got \"$v\".")
        else -> throw BadInput("\"$key\" must be a number.")
    }
    if (d.isNaN() || d.isInfinite()) throw BadInput("\"$key\" must be a finite number.")
    return d.roundToInt()
}

internal fun JSONObject.requireInt(key: String): Int =
    int(key) ?: throw BadInput("Missing required \"$key\".")

internal fun JSONObject.bool(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    return when (val v = opt(key)) {
        null -> null
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> when (v.trim().lowercase()) {
            "true", "yes", "on", "1" -> true
            "false", "no", "off", "0" -> false
            else -> throw BadInput("\"$key\" must be true or false.")
        }
        else -> throw BadInput("\"$key\" must be true or false.")
    }
}

/** String list from a JSON array (or a comma-separated string, for robustness). */
internal fun JSONObject.strList(key: String): List<String> {
    if (!has(key) || isNull(key)) return emptyList()
    return when (val v = opt(key)) {
        null -> emptyList()
        is JSONArray -> (0 until v.length()).mapNotNull { i ->
            v.opt(i)?.takeUnless { it == JSONObject.NULL }?.toString()?.trim()?.ifEmpty { null }
        }
        is String -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        else -> throw BadInput("\"$key\" must be a list of strings.")
    }
}

/** Enum value, case-insensitive, with optional aliases; null when absent. */
internal fun JSONObject.choice(key: String, allowed: List<String>, aliases: Map<String, String> = emptyMap()): String? {
    val raw = str(key)?.lowercase()?.replace(' ', '_')?.replace('-', '_') ?: return null
    val value = aliases[raw] ?: raw
    if (value !in allowed) throw BadInput("\"$key\" must be one of ${allowed.joinToString()}, got \"$raw\".")
    return value
}

// ---- Results ----

internal fun ok(text: String, chip: String? = null) = ToolResult(text, isError = false, chip = chip)

/** Success whose [spoken] line is the complete reply (no second model round). */
internal fun done(text: String, spoken: String, chip: String? = null) = ToolResult(text, isError = false, chip = chip, spoken = spoken)

internal fun fail(text: String, chip: String? = null) = ToolResult(text, isError = true, chip = chip)

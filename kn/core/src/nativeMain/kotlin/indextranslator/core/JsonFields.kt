// Reading a request's JSON object field by field: a wrong field is a `400 invalid_request` naming it. JSON `null`
// counts as not sent.

package indextranslator.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** The field, or null when it is missing or JSON null. */
fun JsonObject.present(field: String): JsonElement? = this[field]?.takeUnless { it is JsonNull }

private fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Characters as JSON Schema counts them: code points, not UTF-16 units. */
fun String.codePointCount(): Int = length - count { it.isLowSurrogate() }

fun JsonObject.optionalString(field: String, maxLength: Int = Int.MAX_VALUE): String? {
    val value = present(field) ?: return null
    val s = value.stringOrNull() ?: throw invalid("$field must be a string", field)
    if (s.length > maxLength && s.codePointCount() > maxLength) {
        throw invalid("$field must be at most $maxLength characters", field)
    }
    return s
}

/** A string with a non-whitespace character; missing, not a string and blank are equally wrong. */
fun JsonObject.requiredString(field: String, maxLength: Int = Int.MAX_VALUE): String {
    val s = present(field)?.stringOrNull()
    if (s == null || s.isBlank()) throw invalid("$field must be a non-empty string", field)
    if (s.length > maxLength && s.codePointCount() > maxLength) {
        throw invalid("$field must be at most $maxLength characters", field)
    }
    return s
}

fun JsonObject.optionalStringList(field: String): List<String>? {
    val value = present(field) ?: return null
    val items = (value as? JsonArray)?.map { it.stringOrNull() }
    if (items == null || items.any { it == null }) throw invalid("$field must be an array of strings", field)
    return items.filterNotNull()
}

fun JsonObject.optionalBoolean(field: String): Boolean? {
    val value = present(field) ?: return null
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        ?: throw invalid("$field must be a boolean", field)
}

/** An integer (`2` or `2.0`, as JavaScript's Number.isInteger would take it). */
fun JsonObject.optionalLong(field: String): Long? {
    val value = present(field) ?: return null
    val p = (value as? JsonPrimitive)?.takeUnless { it.isString } ?: throw invalid("$field must be an integer", field)
    return p.longOrNull ?: p.doubleOrNull?.takeIf { it == kotlin.math.floor(it) && it.isFinite() }?.toLong()
        ?: throw invalid("$field must be an integer", field)
}

fun JsonObject.optionalNumber(field: String): Double? {
    val value = present(field) ?: return null
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
        ?: throw invalid("$field must be a number", field)
}

/** An object of strings (a glossary). */
fun JsonObject.optionalStringMap(field: String, what: String): Map<String, String>? {
    val value = present(field) ?: return null
    val obj = value as? JsonObject ?: throw invalid("$field must be $what", field)
    return obj.mapValues { (_, v) -> v.stringOrNull() ?: throw invalid("$field values must be strings", field) }
}

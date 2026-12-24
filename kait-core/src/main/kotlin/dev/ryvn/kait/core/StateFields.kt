package dev.ryvn.kait.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.UUID

// The fields of a turn's stored state, read strictly: each throws when the field is missing, of another type or out of range.

internal fun textIn(fields: JsonObject, key: String): String =
    fields.getValue(key).jsonPrimitive.also { require(it.isString) { "$key is not text" } }.content

internal fun flagIn(fields: JsonObject, key: String): Boolean =
    fields.getValue(key).jsonPrimitive.also { require(!it.isString) { "$key is not true or false" } }.boolean

internal fun uuidIn(fields: JsonObject, key: String): String =
    textIn(fields, key).also { require(UUID.fromString(it).toString() == it) { "$key is not a lowercase UUID" } }

internal fun countIn(fields: JsonObject, key: String): Int =
    fields.getValue(key).jsonPrimitive.also { require(!it.isString) { "$key is not a number" } }.int
        .also { require(it >= 0) { "$key is negative" } }

internal fun countLongIn(fields: JsonObject, key: String): Long =
    fields.getValue(key).jsonPrimitive.also { require(!it.isString) { "$key is not a number" } }.long
        .also { require(it >= 0) { "$key is negative" } }

/** The call that `step` and `index` of [fields] name. */
internal fun positionIn(fields: JsonObject): CallPosition = CallPosition(countIn(fields, "step"), countIn(fields, "index"))

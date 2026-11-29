package com.chickinfry

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Describes the source of a read result and when it was saved on this device. */
data class ReadMetadata(val fromCache: Boolean = false, val pending: Boolean = false, val storedAt: String? = null)

/** Projection of the declared result fields, used by generated clients. */
class ReadFields(private val fields: Map<String, ReadFields?>) {
    internal fun project(json: JsonObject): JsonObject = JsonObject(buildMap {
        for ((key, nested) in fields) {
            val value = json[key] ?: continue
            put(key, when {
                nested == null -> value
                value is JsonObject -> nested.project(value)
                value is JsonArray -> JsonArray(value.map { nested.project(it as JsonObject) })
                else -> value
            })
        }
    })
}

/** Calls a generated read and uses device storage when a device session is attached. */
suspend fun <T> Transport.invokeOfflineRead(
    operation: String, input: JsonObject, revision: String, publicOperation: Boolean,
    fields: ReadFields, decode: (JsonObject, ReadMetadata) -> T,
): T = if (this is HttpTransport) invokeRead(operation, input, revision, publicOperation, fields, decode)
    else if (publicOperation) invokePublic(operation, input) { decode(it, ReadMetadata()) }
    else invoke(operation, input) { decode(it, ReadMetadata()) }

/** Calls a generated operation whose declaration disables offline handling. */
suspend fun <T> Transport.invokeOfflineDisabled(
    operation: String, input: JsonObject, publicOperation: Boolean, decode: (JsonObject) -> T,
): T = try {
    if (publicOperation) invokePublic(operation, input, decode) else invoke(operation, input, decode)
} catch (failure: ClientError) {
    if (!failure.connectionLost) throw failure
    throw ClientError("offline_unavailable", failure.status, failure.outcomeUnknown)
}

internal fun digest(vararg values: String): String = MessageDigest.getInstance("SHA-256")
    .digest(JsonArray(values.map(::JsonPrimitive)).toString().toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

internal fun canonicalInput(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonicalInput(it.value) })
    is JsonArray -> JsonArray(value.map(::canonicalInput))
    else -> value
}

internal fun storageFailure(reason: String): ClientError = ClientError("offline_storage_error").also { it.reason = reason }

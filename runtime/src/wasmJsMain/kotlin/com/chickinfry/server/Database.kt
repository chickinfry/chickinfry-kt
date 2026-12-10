@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.chickinfry.server

import kotlinx.coroutines.await
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toJsString

@JsFun("(text) => globalThis.__chik.db(new TextEncoder().encode(text)).then(bytes => new TextDecoder('utf-8', { fatal: true }).decode(bytes.slice()))")
private external fun hostDatabase(text: JsString): Promise<JsString>

@JsFun("(text) => JSON.stringify(text)")
internal external fun quoteJson(text: JsString): JsString

@JsFun("(text) => { const value = JSON.parse(text); if (value === null || typeof value !== 'object' || Array.isArray(value)) throw new Error('Invalid database response'); return value; }")
private external fun parseDatabase(text: JsString): JsonObject

@JsFun("(value) => Object.keys(value).length")
internal external fun fieldCount(value: JsonObject): Int

@JsFun("(value, name) => Object.hasOwn(value, name)")
internal external fun hasField(value: JsonObject, name: JsString): Boolean

@JsFun("(value, name) => { const item = value[name]; return typeof item === 'string' ? item : null; }")
private external fun databaseString(value: JsonObject, name: JsString): JsString?

@JsFun("(value, name) => Number.isInteger(value[name]) && value[name] >= -2147483648 && value[name] <= 2147483647 ? value[name] : NaN")
private external fun databaseInteger(value: JsonObject, name: JsString): Double

@JsFun("(value) => Number.isSafeInteger(value.lease) && value.lease > 0 ? value.lease : NaN")
private external fun databaseLease(value: JsonObject): Double

// A begin reply is {lease}, or {lease, supportsShareLock: boolean} when capabilities were requested.
@JsFun("(value) => { const size = Object.keys(value).length; return size === 1 ? 0 : size === 2 && typeof value.supportsShareLock === 'boolean' ? (value.supportsShareLock ? 1 : 0) : -1; }")
private external fun shareLockSupport(value: JsonObject): Int

@JsFun("(value, name) => value[name] === null")
private external fun databaseNull(value: JsonObject, name: JsString): Boolean

@JsFun("(value) => { if (!Array.isArray(value.rows)) throw new Error('Invalid database rows'); return value.rows.length; }")
private external fun rowCount(value: JsonObject): Int

@JsFun("(value, index) => { const row = value.rows[index]; if (row === null || typeof row !== 'object' || Array.isArray(row)) throw new Error('Invalid database row'); return row; }")
private external fun databaseRow(value: JsonObject, index: Int): JsonObject

/**
 * A database operation failure.
 *
 * [code] is `not_found` for a missing row, a five-character SQLSTATE code
 * for a database driver failure, or null for other failures.
 */
class DatabaseError internal constructor(internal val classification: String) : Exception("Database operation failed") {
    val code: String? = classification.takeIf { it == "not_found" ||
        (it.length == 5 && it.all { char -> char in 'A'..'Z' || char in '0'..'9' }) }
}

enum class TransactionState { ACTIVE, COMMITTED, ROLLED_BACK, COMMIT_UNKNOWN }

/** A request-owned connection. SQL is accessible only inside the runtime ORM. */
class DatabaseConnection private constructor(
    private val requestId: Double,
    private val lease: Long?,
    private val borrowed: Boolean = false,
    private val supportsShareLock: Boolean = false,
) {
    internal companion object {
        fun borrowed(rid: Double, lease: Long) = DatabaseConnection(rid, lease, borrowed = true)
    }

    private var revoked = false

    internal fun revokeBorrowed() {
        if (borrowed) revoked = true
    }

    constructor(requestId: Double) : this(requestId, null) {
        require(requestId > 0 && requestId <= 9007199254740991.0 && requestId % 1.0 == 0.0)
    }

    var transactionState: TransactionState = TransactionState.ACTIVE
        private set
    private var transactionRunning = false

    internal fun ensureActive() {
        if (revoked) throw DatabaseError("invalid_host_call")
        check(transactionState == TransactionState.ACTIVE) { "Transaction has ended" }
    }

    internal fun ensureShareLock() {
        ensureActive()
        check(lease != null && !borrowed && supportsShareLock) {
            "This connection does not support shared read locks in an active transaction."
        }
    }

    private suspend fun call(op: String, query: String? = null, params: List<Any?> = emptyList(), includeCapabilities: Boolean = false): JsonObject {
        ensureActive()
        val frame = buildString {
            append("{\"rid\":").append(requestId.toLong().toString()).append(",\"op\":").append(jsonValue(op))
            if (lease != null) append(",\"lease\":").append(lease.toString())
            if (includeCapabilities) append(",\"includeCapabilities\":true")
            if (query != null) append(",\"sql\":").append(jsonValue(query)).append(",\"params\":[")
                .append(joinStrings(params.map(::jsonValue), ",")).append("]")
            append("}")
        }
        val raw = hostDatabase(frame.toJsString()).await()
        if (borrowed) ensureActive()
        val response = parseDatabase(raw)
        if (hasField(response, "error".toJsString())) {
            val code = databaseString(response, "error".toJsString())?.toString()
            if (fieldCount(response) != 1 || code == null || !(code in listOf("commit_unknown", "database_failed", "invalid_host_call") ||
                (code.length == 5 && code.all { it in 'A'..'Z' || it in '0'..'9' }))) {
                throw DatabaseError("database_failed")
            }
            throw DatabaseError(code)
        }
        return response
    }

    internal suspend fun query(sql: String, params: List<Any?>): List<JsonObject> {
        val response = call(if (lease == null) "query" else "exec", sql, params)
        if (fieldCount(response) != 1 || !hasField(response, "rows".toJsString())) throw DatabaseError("database_failed")
        return List(rowCount(response)) { databaseRow(response, it) }
    }

    suspend fun <T> transaction(work: suspend (DatabaseConnection) -> T): T {
        ensureActive()
        if (borrowed) throw DatabaseError("invalid_host_call")
        check(lease == null && !transactionRunning) { "Nested transactions are not supported" }
        transactionRunning = true
        try {
            var negotiated = true
            val response = try { call("begin", includeCapabilities = true) } catch (error: DatabaseError) {
                // Hosts that predate capability negotiation reject the extra field before opening a transaction.
                if (error.classification != "invalid_host_call") throw error
                negotiated = false
                call("begin")
            }
            val id = databaseLease(response)
            if (id.isNaN() || id <= 0) throw DatabaseError("database_failed")
            val shareLock = shareLockSupport(response)
            val connection = DatabaseConnection(requestId, id.toLong(), supportsShareLock = shareLock == 1)
            if (shareLock < 0 || (!negotiated && fieldCount(response) != 1)) {
                // The host already opened this transaction, so an unusable reply must still close it.
                try { connection.call("rollback") } catch (_: Throwable) { }
                finally { connection.transactionState = TransactionState.ROLLED_BACK }
                throw DatabaseError("database_failed")
            }
            val value = try { work(connection) } catch (error: Throwable) {
                try { connection.call("rollback") } catch (_: Throwable) { }
                finally { connection.transactionState = TransactionState.ROLLED_BACK }
                throw error
            }
            try {
                val committed = connection.call("commit")
                if (fieldCount(committed) != 0) throw DatabaseError("commit_unknown")
                connection.transactionState = TransactionState.COMMITTED
            } catch (error: Throwable) {
                connection.transactionState = if (error is DatabaseError && error.classification != "commit_unknown")
                    TransactionState.ROLLED_BACK else TransactionState.COMMIT_UNKNOWN
                throw error
            }
            return value
        } finally { transactionRunning = false }
    }
}

internal fun jsonValue(value: Any?): String = when (value) {
    null -> "null"
    is String -> quoteJson(value.toJsString()).toString()
    is Int -> value.toString()
    is Long -> {
        require(value in -9007199254740991L..9007199254740991L)
        value.toString()
    }
    else -> error("Unsupported database value")
}

// Every runtime language represents counts exactly up to 2^53 - 1, so larger counts are rejected.
internal fun decodeCount(rows: List<JsonObject>): Long {
    val row = rows.singleOrNull()?.takeIf { fieldCount(it) == 1 }
    val text = row?.let { databaseString(it, "count".toJsString())?.toString() }
    val count = text?.takeIf { it.length in 1..16 && it.all { char -> char in '0'..'9' } }?.toLong()
    if (count == null || count > 9007199254740991L) throw DatabaseError("database_failed")
    return count
}

internal fun decodeRow(row: JsonObject, table: TableDefinition): Map<String, Any?> {
    if (fieldCount(row) != table.columns.size) throw DatabaseError("database_failed")
    val values = DatabaseRow()
    table.columns.forEach { column ->
        val name = column.name.toJsString()
        if (!hasField(row, name)) throw DatabaseError("database_failed")
        val value = if (databaseNull(row, name)) null else if (column.kind == ColumnKind.INTEGER) {
            val number = databaseInteger(row, name)
            if (number.isNaN()) throw DatabaseError("database_failed")
            number.toInt()
        } else databaseString(row, name)?.toString() ?: throw DatabaseError("database_failed")
        values[column.name] = validateValue(column, value)
    }
    return values
}

// Standard map formatting retains an unsupported character append.
private class DatabaseRow : AbstractMap<String, Any?>() {
    private val fields = mutableListOf<ValueEntry>()
    operator fun set(name: String, value: Any?) {
        val index = fields.indexOfFirst { it.key == name }
        val entry = ValueEntry(name, value)
        if (index < 0) fields.add(entry) else fields[index] = entry
    }
    override val entries: Set<Map.Entry<String, Any?>>
        get() = object : AbstractSet<Map.Entry<String, Any?>>() {
            override val size: Int get() = fields.size
            override fun iterator(): Iterator<Map.Entry<String, Any?>> = fields.iterator()
        }
    override fun toString(): String = fields.foldIndexed("{") { index, text, entry ->
        text + (if (index == 0) "" else ", ") + entry.key + "=" + entry.value
    } + "}"
    private data class ValueEntry(override val key: String, override val value: Any?) : Map.Entry<String, Any?> {
        override fun equals(other: Any?): Boolean = other is Map.Entry<*, *> && key == other.key && value == other.value
        override fun hashCode(): Int = key.hashCode() xor (value?.hashCode() ?: 0)
    }
}

package com.chickinfry

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val DEVICE_LIMIT = 2 * 1024 * 1024
private const val GROUP_OR_OTHER_WRITE = 0x12
private const val STICKY_BIT = 0x200
private val deviceLocks = Array(32) { Any() }
private val fileMode = PosixFilePermissions.fromString("rw-------")
private val directoryMode = PosixFilePermissions.fromString("rwx------")
private val fileAttribute = PosixFilePermissions.asFileAttribute(fileMode)

internal data class DeviceSession(val credentials: SessionCredentials, val generation: String)

/** Durable JVM session and read store for an app-private directory on a local POSIX filesystem. */
class DeviceStore(origin: String, projectId: String, environment: String, directory: Path) : SessionStore {
    override val origin: String = validateOrigin(origin).toString().removeSuffix("/")
    private val directory = directory.toAbsolutePath().normalize()
    private val scope = digest(this.origin, projectId, environment)

    init {
        if (projectId.isBlank() || environment.isBlank() || this.directory.parent == null) {
            throw ClientError("invalid_argument")
        }
    }

    override suspend fun read(): SessionCredentials? = session()?.credentials

    internal suspend fun session(): DeviceSession? = locked { state -> state.read()?.session }

    override suspend fun compareAndSet(expected: SessionCredentials?, replacement: SessionCredentials?): Boolean =
        locked { disk ->
            val previous = disk.read()
            if (previous?.session?.credentials != expected) return@locked false
            if (replacement == null) {
                disk.clear()
            } else {
                val sameSession = expected?.userId == replacement.userId && expected.sessionId == replacement.sessionId
                val generation = if (sameSession) checkNotNull(previous).session.generation else UUID.randomUUID().toString()
                val next = if (sameSession) checkNotNull(previous).copy(session = DeviceSession(replacement, generation))
                    else DeviceState(scope, DeviceSession(replacement, generation), System.currentTimeMillis(), linkedMapOf())
                disk.write(next)
                if (previous == null) disk.activate()
            }
            true
        }

    internal suspend fun storeRead(
        session: DeviceSession, key: String, json: JsonObject,
    ): String = locked { disk ->
        val state = requireSession(disk.read(), session)
        val now = System.currentTimeMillis()
        val storedAt = Instant.ofEpochMilli(now).toString()
        state.entries.remove(key)
        state.entries[key] = CachedRead(storedAt, json)
        val next = state.copy(observedAt = maxOf(now, state.observedAt))
        val encoded = next.encode()
        var remainingBytes = encoded.size
        val oldest = next.entries.iterator()
        while (remainingBytes > DEVICE_LIMIT) {
            val entry = oldest.next()
            if (entry.key == key) throw storageFailure("capacity")
            val encodedEntry = JsonObject(mapOf(entry.key to entry.value.encode())).toString()
            remainingBytes -= encodedEntry.toByteArray(Charsets.UTF_8).size - 1
            oldest.remove()
        }
        if (remainingBytes == encoded.size) disk.write(next, encoded) else disk.write(next)
        storedAt
    }

    internal suspend fun logout(selected: (SessionCredentials?) -> Unit): Unit = locked { disk ->
        try { selected(disk.read()?.session?.credentials) }
        finally { disk.clear() }
    }

    internal suspend fun <T> restoreRead(
        session: DeviceSession, key: String, decode: (JsonObject, ReadMetadata) -> T,
    ): T = locked { disk ->
        val state = requireSession(disk.read(), session)
        val now = System.currentTimeMillis()
        val previous = state.observedAt
        if (now > previous) disk.write(state.copy(observedAt = now))
        val expires = parseTime(state.session.credentials.expiresAt) ?: throw ClientError("unauthenticated")
        if (now < previous || !Instant.ofEpochMilli(now).isBefore(expires)) throw ClientError("unauthenticated")
        val cached = state.entries[key] ?: throw ClientError("offline_cache_miss")
        try {
            decode(cached.json, ReadMetadata(fromCache = true, storedAt = cached.storedAt))
        } catch (_: SerializationException) {
            throw storageFailure("corrupt")
        }
    }

    private fun requireSession(state: DeviceState?, expected: DeviceSession): DeviceState {
        if (state == null || state.session.generation != expected.generation) throw ClientError("unauthenticated")
        return state
    }

    private suspend fun <T> locked(work: (DeviceDisk) -> T): T = runInterruptible(Dispatchers.IO) {
        try {
            val parent = directory.parent.toRealPath()
            val path = parent.resolve(directory.fileName)
            val owner = path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
            var ancestor: Path? = parent
            while (ancestor != null) {
                val mode = Files.getAttribute(ancestor, "unix:mode", NOFOLLOW_LINKS) as Int
                val ancestorOwner = Files.getOwner(ancestor, NOFOLLOW_LINKS)
                if ((ancestorOwner != owner && ancestorOwner.name != "root") ||
                    (mode and GROUP_OR_OTHER_WRITE != 0 && mode and STICKY_BIT == 0)) throw storageFailure("permission")
                ancestor = ancestor.parent
            }
            try { Files.createDirectory(path, PosixFilePermissions.asFileAttribute(directoryMode)) }
            catch (_: FileAlreadyExistsException) { /* Another instance may already own the path. */ }
            val attributes = Files.readAttributes(path, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isDirectory || attributes.permissions() != directoryMode || attributes.owner() != owner) {
                throw storageFailure("permission")
            }
            val identity = attributes.fileKey() ?: throw storageFailure("unavailable")
            val guard = deviceLocks[(identity.hashCode() and Int.MAX_VALUE) % deviceLocks.size]
            synchronized(guard) {
                val lock = path.resolve("$scope.lock")
                try { secureFile(lock, owner) } catch (_: NoSuchFileException) { }
                FileChannel.open(lock, setOf(READ, WRITE, CREATE, NOFOLLOW_LINKS), fileAttribute).use { channel ->
                    secureFile(lock, owner)
                    channel.lock().use {
                        val disk = DeviceDisk(path, scope, owner, channel)
                        disk.cleanTemporary()
                        work(disk)
                    }
                }
            }
        } catch (_: AccessDeniedException) {
            throw storageFailure("permission")
        } catch (_: SecurityException) {
            throw storageFailure("permission")
        } catch (_: UnsupportedOperationException) {
            throw storageFailure("unavailable")
        } catch (_: IOException) {
            throw storageFailure(try {
                if (Files.getFileStore(directory.parent).usableSpace < DEVICE_LIMIT) "capacity" else "unavailable"
            } catch (_: IOException) { "unavailable" })
        }
    }

    override fun toString(): String = "DeviceStore"
}

private class DeviceDisk(
    private val directory: Path, private val scope: String, private val owner: UserPrincipal,
    private val lock: FileChannel,
) {
    private val file = directory.resolve("$scope.json")
    private val temporary = directory.resolve("$scope.tmp")

    fun cleanTemporary() { remove(temporary) }

    fun read(): DeviceState? {
        val marker = ByteBuffer.allocate(1)
        when (lock.read(marker, 0)) {
            -1 -> Unit
            1 -> when (marker[0].toInt()) {
                0 -> Unit
                1 -> return null
                else -> throw storageFailure("corrupt")
            }
            else -> throw storageFailure("corrupt")
        }
        return try {
            secureFile(file, owner)
            FileChannel.open(file, READ, NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                if (size !in 1..DEVICE_LIMIT.toLong()) throw storageFailure("corrupt")
                val bytes = ByteBuffer.allocate(size.toInt())
                while (bytes.hasRemaining()) if (channel.read(bytes) == -1) throw storageFailure("corrupt")
                (bytes as java.nio.Buffer).flip()
                val json = Charsets.UTF_8.newDecoder().decode(bytes).toString()
                val state = Json.parseToJsonElement(json) as? JsonObject ?: throw storageFailure("corrupt")
                decodeState(state, scope)
            }
        } catch (_: NoSuchFileException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw storageFailure("corrupt")
        } catch (_: SerializationException) {
            throw storageFailure("corrupt")
        }
    }

    fun clear() {
        // Fence readers before unlinking so a failed delete cannot revive the previous session.
        mark(1)
        Files.deleteIfExists(file)
        syncDirectory()
    }

    fun activate() { mark(0) }

    private fun mark(value: Byte) {
        if (lock.write(ByteBuffer.wrap(byteArrayOf(value)), 0) != 1) throw storageFailure("unavailable")
        lock.force(true)
        syncDirectory()
    }

    fun write(state: DeviceState, data: ByteArray = state.encode()) {
        if (data.size > DEVICE_LIMIT) throw storageFailure("capacity")
        FileChannel.open(temporary, setOf(WRITE, CREATE_NEW, NOFOLLOW_LINKS), fileAttribute).use { channel ->
            try {
                val bytes = ByteBuffer.wrap(data)
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
                Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
                syncDirectory()
            } finally { remove(temporary) }
        }
    }

    private fun remove(path: Path) {
        try {
            secureFile(path, owner)
            Files.delete(path)
        } catch (_: NoSuchFileException) { }
    }

    private fun syncDirectory() { FileChannel.open(directory, READ, NOFOLLOW_LINKS).use { it.force(true) } }
}

private fun secureFile(path: Path, owner: UserPrincipal) {
    val attributes = Files.readAttributes(path, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
    if (!attributes.isRegularFile || attributes.permissions() != fileMode || attributes.owner() != owner ||
        (Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) as Number).toLong() != 1L) throw storageFailure("permission")
}

private data class CachedRead(val storedAt: String, val json: JsonObject) {
    fun encode(): JsonObject = buildJsonObject {
        put("storedAt", storedAt)
        put("json", json)
    }
}

private data class DeviceState(
    val scope: String, val session: DeviceSession, val observedAt: Long, val entries: LinkedHashMap<String, CachedRead>,
) {
    fun encode(): ByteArray = buildJsonObject {
        put("version", 1)
        put("scope", scope)
        put("generation", session.generation)
        put("observedAt", observedAt)
        put("session", buildJsonObject {
            val credentials = session.credentials
            put("access_token", credentials.accessToken)
            put("refresh_token", credentials.refreshToken)
            put("expires_at", credentials.expiresAt)
            put("refresh_expires_at", credentials.refreshExpiresAt)
            put("user_id", credentials.userId)
            put("session_id", credentials.sessionId)
        })
        put("entries", buildJsonObject {
            for ((key, entry) in entries) put(key, entry.encode())
        })
    }.toString().toByteArray(Charsets.UTF_8)
}

private fun decodeState(json: JsonObject, scope: String): DeviceState {
    if (json["version"] != JsonPrimitive(1) || json["scope"] != JsonPrimitive(scope)) throw storageFailure("corrupt")
    val generation = json.string("generation")
    val observedAt = (json["observedAt"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
        ?: throw storageFailure("corrupt")
    val sessionObject = json["session"] as? JsonObject ?: throw storageFailure("corrupt")
    val credentials = try { WireResponse(sessionObject, 200).credentials() }
        catch (_: ClientError) { throw storageFailure("corrupt") }
    val entries = linkedMapOf<String, CachedRead>()
    val rawEntries = json["entries"] as? JsonObject ?: throw storageFailure("corrupt")
    for ((key, value) in rawEntries) {
        val entry = value as? JsonObject ?: throw storageFailure("corrupt")
        val storedAt = entry.string("storedAt")
        if (parseTime(storedAt) == null) throw storageFailure("corrupt")
        val wire = entry["json"] as? JsonObject ?: throw storageFailure("corrupt")
        entries[key] = CachedRead(storedAt, wire)
    }
    return DeviceState(scope, DeviceSession(credentials, generation), observedAt, entries)
}

private fun JsonObject.string(name: String): String = (this[name] as? JsonPrimitive)
    ?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() } ?: throw storageFailure("corrupt")

private fun parseTime(value: String): Instant? = try { Instant.parse(value) } catch (_: DateTimeParseException) { null }

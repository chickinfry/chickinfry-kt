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
import java.nio.file.Paths
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.spec.AlgorithmParameterSpec
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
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
internal val runningOnAndroid = System.getProperty("java.vm.name") == "Dalvik"
private val deviceLocks = Array(32) { Any() }
private val fileMode = PosixFilePermissions.fromString("rw-------")
private val directoryMode = PosixFilePermissions.fromString("rwx------")
private val fileAttribute = PosixFilePermissions.asFileAttribute(fileMode)

internal data class DeviceSession(val credentials: SessionCredentials, val generation: String)
private data class PendingAttempt(val id: String, val email: String, val startedAt: Long)
private data class SignupMemory(val fence: String, val attempts: List<PendingAttempt>)
private val signupMemory = ConcurrentHashMap<Pair<Path, String>, SignupMemory>()
private const val SIGNUP_LIFETIME_MILLIS = 86_400_000L

internal fun androidNoBackupDirectory(): Path {
    try {
        // Android initializes the process temp directory from the application's cache directory.
        val cache = Paths.get(System.getProperty("java.io.tmpdir", "")).toRealPath()
        val app = cache.parent ?: throw storageFailure("permission")
        val root = app.parent ?: throw storageFailure("permission")
        val uid = Class.forName("android.os.Process").getMethod("myUid").invoke(null) as Int
        val usersRoot = root.parent?.toString().orEmpty()
        val androidUsers = usersRoot == "/data/user" ||
            Regex("/mnt/expand/[0-9a-fA-F-]{36}/user").matches(usersRoot)
        val appRoot = root.toString() == "/data/data" ||
            (androidUsers && root.fileName.toString().toIntOrNull() != null)
        if (cache.fileName.toString() != "cache" || !appRoot ||
            Files.getAttribute(app, "unix:uid", NOFOLLOW_LINKS) != uid) throw storageFailure("permission")
        val base = app.resolve("no_backup")
        try { Files.createDirectory(base, PosixFilePermissions.asFileAttribute(directoryMode)) }
        catch (_: FileAlreadyExistsException) { /* The Android context or another process created it. */ }
        if (!Files.isDirectory(base, NOFOLLOW_LINKS) ||
            Files.getAttribute(base, "unix:uid", NOFOLLOW_LINKS) != uid) throw storageFailure("permission")
        return base
    } catch (_: SecurityException) {
        throw storageFailure("permission")
    } catch (_: ReflectiveOperationException) {
        throw storageFailure("unavailable")
    } catch (_: IOException) {
        throw storageFailure("unavailable")
    }
}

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
        replaceSession(expected, replacement)

    internal suspend fun replaceSession(
        expected: SessionCredentials?, replacement: SessionCredentials?, verificationFence: String? = null,
        verificationAttempt: String? = null, verificationEmail: String? = null,
    ): Boolean =
        locked { disk ->
            val fence = disk.signupFence()
            if (verificationFence != null && fence != verificationFence) return@locked false
            val previous = disk.read()
            if (previous?.session?.credentials != expected) return@locked false
            if (replacement == null) {
                disk.clear()
            } else {
                val sameSession = expected?.userId == replacement.userId && expected.sessionId == replacement.sessionId
                val switchedAccount = expected != null && expected.userId != replacement.userId
                val memorySignups = disk.memorySignups(fence)
                val consumedEmail = verificationEmail ?: (memorySignups + previous?.attempts.orEmpty())
                    .firstOrNull { it.id == verificationAttempt }?.email
                val generation = if (sameSession) checkNotNull(previous?.session).generation else UUID.randomUUID().toString()
                val next = if (sameSession) checkNotNull(previous).copy(session = DeviceSession(replacement, generation))
                    else DeviceState(scope, DeviceSession(replacement, generation), System.currentTimeMillis(), linkedMapOf(),
                        if (switchedAccount) emptyList() else previous?.attempts.orEmpty())
                disk.write(next.copy(attempts = next.attempts.filterNot { it.email == consumedEmail }))
                if (!sameSession) disk.fenceSignup()
                val retained = if (switchedAccount) emptyList() else memorySignups.filterNot { it.email == consumedEmail }
                disk.keepMemorySignups(disk.signupFence(), retained)

                if (previous == null) disk.activate()
            }
            true
        }

    internal suspend fun signupFence(): String = locked { it.signupFence() }

    internal suspend fun verificationStart(): Pair<DeviceSession?, String> =
        locked { it.read()?.session to it.signupFence() }

    internal suspend fun pendingSignup(): String? = pendingSignupSelection().first

    internal suspend fun pendingSignupSelection(): Pair<String?, String> = locked { disk ->
        val state = disk.read()
        val fence = disk.signupFence()
        val now = System.currentTimeMillis()
        val remaining = state?.attempts.orEmpty().filter { now < it.startedAt || now - it.startedAt < SIGNUP_LIFETIME_MILLIS }
        if (state != null && remaining.size != state.attempts.size) disk.write(state.copy(attempts = remaining))
        val memorySignups = disk.memorySignups(fence).filter { now < it.startedAt || now - it.startedAt < SIGNUP_LIFETIME_MILLIS }
        disk.keepMemorySignups(fence, memorySignups)
        val selected = (remaining + memorySignups).distinctBy { it.id }.singleOrNull()?.takeIf { now >= it.startedAt }?.id
        selected to fence
    }

    internal suspend fun saveSignup(fence: String, id: String, email: String, startedAt: Long) = locked { disk ->
        if (disk.signupFence() != fence) return@locked
        val now = System.currentTimeMillis()
        val previous = disk.read()
        val state = previous ?: DeviceState(scope, null, now, linkedMapOf())
        val attempts = state.attempts.filter {
            it.id != id && (now < it.startedAt || now - it.startedAt < SIGNUP_LIFETIME_MILLIS)
        }
        val attempt = PendingAttempt(id, email, startedAt)
        try {
            if (attempts.size >= 3) throw storageFailure("capacity")
            disk.write(state.copy(attempts = attempts + attempt))
            if (previous == null) disk.activate()
        } catch (failure: Exception) {
            if (failure !is IOException && (failure !is ClientError ||
                    failure.code != "offline_storage_error" || failure.reason !in setOf("capacity", "permission", "unavailable"))) {
                throw failure
            }
            val memorySignups = disk.memorySignups(fence).filterNot { it.id == id } + attempt
            disk.keepMemorySignups(fence, memorySignups.sortedByDescending { it.startedAt }.take(3))
        }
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
        val expires = parseTime(checkNotNull(state.session).credentials.expiresAt) ?: throw ClientError("unauthenticated")
        if (now < previous || !Instant.ofEpochMilli(now).isBefore(expires)) throw ClientError("unauthenticated")
        val cached = state.entries[key] ?: throw ClientError("offline_cache_miss")
        try {
            decode(cached.json, ReadMetadata(fromCache = true, storedAt = cached.storedAt))
        } catch (_: SerializationException) {
            throw storageFailure("corrupt")
        }
    }

    private fun requireSession(state: DeviceState?, expected: DeviceSession): DeviceState {
        if (state == null || state.session?.generation != expected.generation) throw ClientError("unauthenticated")
        return state
    }

    private suspend fun <T> locked(work: (DeviceDisk) -> T): T = runInterruptible(Dispatchers.IO) {
        try {
            val parent = directory.parent.toRealPath()
            val path = parent.resolve(directory.fileName)
            val owner = if (runningOnAndroid) {
                if (parent != androidNoBackupDirectory()) throw storageFailure("permission")
                Files.getOwner(parent, NOFOLLOW_LINKS)
            } else path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
            var ancestor: Path? = if (runningOnAndroid) null else parent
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
        } catch (_: ReflectiveOperationException) {
            throw storageFailure("unavailable")
        } catch (_: GeneralSecurityException) {
            throw storageFailure("unavailable")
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
    private val memoryScope = directory to scope

    fun memorySignups(fence: String): List<PendingAttempt> =
        signupMemory[memoryScope]?.takeIf { it.fence == fence }?.attempts.orEmpty()

    fun keepMemorySignups(fence: String, attempts: List<PendingAttempt>) {
        if (attempts.isEmpty()) signupMemory.remove(memoryScope)
        else signupMemory[memoryScope] = SignupMemory(fence, attempts)
    }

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
                val maximum = DEVICE_LIMIT + if (runningOnAndroid) 28 else 0
                if (size !in 1..maximum.toLong()) throw storageFailure("corrupt")
                val bytes = ByteBuffer.allocate(size.toInt())
                while (bytes.hasRemaining()) if (channel.read(bytes) == -1) throw storageFailure("corrupt")
                val plaintext = if (runningOnAndroid) androidOpen(scope, bytes.array()) else bytes.array()
                val json = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plaintext)).toString()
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
        fenceSignup()
        signupMemory.remove(memoryScope)
        Files.deleteIfExists(file)
        syncDirectory()
    }

    fun signupFence(): String {
        val bytes = ByteBuffer.allocate(36)
        var offset = 1L
        while (bytes.hasRemaining()) {
            val count = lock.read(bytes, offset)
            if (count < 0 && offset == 1L) return ""
            if (count <= 0) throw storageFailure("corrupt")
            offset += count
        }
        return bytes.array().toString(Charsets.US_ASCII)
    }

    fun fenceSignup() {
        val bytes = ByteBuffer.wrap(UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII))
        var offset = 1L
        while (bytes.hasRemaining()) {
            val count = lock.write(bytes, offset)
            if (count <= 0) throw storageFailure("unavailable")
            offset += count
        }
        lock.force(true)
    }

    fun activate() { mark(0) }

    private fun mark(value: Byte) {
        if (lock.write(ByteBuffer.wrap(byteArrayOf(value)), 0) != 1) throw storageFailure("unavailable")
        lock.force(true)
        syncDirectory()
    }

    fun write(state: DeviceState, data: ByteArray = state.encode()) {
        if (data.size > DEVICE_LIMIT) throw storageFailure("capacity")
        val payload = if (runningOnAndroid) androidSeal(scope, data) else data
        FileChannel.open(temporary, setOf(WRITE, CREATE_NEW, NOFOLLOW_LINKS), fileAttribute).use { channel ->
            try {
                val bytes = ByteBuffer.wrap(payload)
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
    val scope: String, val session: DeviceSession?, val observedAt: Long, val entries: LinkedHashMap<String, CachedRead>,
    val attempts: List<PendingAttempt> = emptyList(),
) {
    fun encode(): ByteArray = buildJsonObject {
        put("version", 1)
        put("scope", scope)
        put("observedAt", observedAt)
        if (session != null) {
            put("generation", session.generation)
            put("session", buildJsonObject {
            val credentials = session.credentials
            put("access_token", credentials.accessToken)
            put("refresh_token", credentials.refreshToken)
            put("expires_at", credentials.expiresAt)
            put("refresh_expires_at", credentials.refreshExpiresAt)
            put("user_id", credentials.userId)
            put("session_id", credentials.sessionId)
            })
        }
        if (attempts.isNotEmpty()) put("attempts", kotlinx.serialization.json.JsonArray(attempts.map { attempt ->
            buildJsonObject {
                put("id", attempt.id)
                put("email", attempt.email)
                put("startedAt", attempt.startedAt)
            }
        }))
        put("entries", buildJsonObject {
            for ((key, entry) in entries) put(key, entry.encode())
        })
    }.toString().toByteArray(Charsets.UTF_8)
}

private fun decodeState(json: JsonObject, scope: String): DeviceState {
    if (json["version"] != JsonPrimitive(1) || json["scope"] != JsonPrimitive(scope)) throw storageFailure("corrupt")
    val observedAt = (json["observedAt"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
        ?: throw storageFailure("corrupt")
    val session = json["session"]?.let { raw ->
        val sessionObject = raw as? JsonObject ?: throw storageFailure("corrupt")
        val credentials = try { WireResponse(sessionObject, 200).credentials() }
            catch (_: ClientError) { throw storageFailure("corrupt") }
        DeviceSession(credentials, json.string("generation"))
    }
    val attempts = json["attempts"]?.let { raw ->
        val values = raw as? kotlinx.serialization.json.JsonArray ?: throw storageFailure("corrupt")
        if (values.size > 3) throw storageFailure("corrupt")
        values.map { value ->
            val attempt = value as? JsonObject ?: throw storageFailure("corrupt")
            val startedAt = (attempt["startedAt"] as? JsonPrimitive)?.takeUnless { it.isString }
                ?.content?.toLongOrNull()?.takeIf { it >= 0 } ?: throw storageFailure("corrupt")
            PendingAttempt(attempt.string("id"), attempt.string("email"), startedAt)
        }
    }.orEmpty()
    val entries = linkedMapOf<String, CachedRead>()
    val rawEntries = json["entries"] as? JsonObject ?: throw storageFailure("corrupt")
    for ((key, value) in rawEntries) {
        val entry = value as? JsonObject ?: throw storageFailure("corrupt")
        val storedAt = entry.string("storedAt")
        if (parseTime(storedAt) == null) throw storageFailure("corrupt")
        val wire = entry["json"] as? JsonObject ?: throw storageFailure("corrupt")
        entries[key] = CachedRead(storedAt, wire)
    }
    if (session == null && entries.isNotEmpty()) throw storageFailure("corrupt")
    return DeviceState(scope, session, observedAt, entries, attempts)
}

private fun JsonObject.string(name: String): String = (this[name] as? JsonPrimitive)
    ?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() } ?: throw storageFailure("corrupt")

private fun parseTime(value: String): Instant? = try { Instant.parse(value) } catch (_: DateTimeParseException) { null }


private fun androidKey(scope: String, create: Boolean): SecretKey {
    val alias = "chickinfry.device.$scope"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val key = store.getKey(alias, null)
    if (key is SecretKey) return key
    if (!create || key != null) throw storageFailure("corrupt")
    val builder = Class.forName("android.security.keystore.KeyGenParameterSpec\$Builder")
    // PURPOSE_ENCRYPT | PURPOSE_DECRYPT from Android KeyProperties.
    val parameters = builder.getConstructor(String::class.java, Int::class.javaPrimitiveType).newInstance(alias, 3)
    builder.getMethod("setBlockModes", Array<String>::class.java).invoke(parameters, arrayOf("GCM"))
    builder.getMethod("setEncryptionPaddings", Array<String>::class.java).invoke(parameters, arrayOf("NoPadding"))
    builder.getMethod("setKeySize", Int::class.javaPrimitiveType).invoke(parameters, 256)
    val spec = builder.getMethod("build").invoke(parameters) as AlgorithmParameterSpec
    return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
}

private fun androidSeal(scope: String, plaintext: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, androidKey(scope, create = true))
    val nonce = cipher.iv
    if (nonce.size != 12) throw storageFailure("unavailable")
    cipher.updateAAD(scope.toByteArray(Charsets.UTF_8))
    return nonce + cipher.doFinal(plaintext)
}

private fun androidOpen(scope: String, envelope: ByteArray): ByteArray {
    if (envelope.size <= 28) throw storageFailure("corrupt")
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, androidKey(scope, create = false), GCMParameterSpec(128, envelope, 0, 12))
    cipher.updateAAD(scope.toByteArray(Charsets.UTF_8))
    return try { cipher.doFinal(envelope, 12, envelope.size - 12) }
        catch (_: javax.crypto.AEADBadTagException) { throw storageFailure("corrupt") }
}

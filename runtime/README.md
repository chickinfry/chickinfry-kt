# Kotlin session transport

Create a transport for one origin and share a session store between clients:

```kotlin
import com.chickinfry.HttpTransport
import com.chickinfry.MemoryStore

val anonymous = HttpTransport("https://api.example.com")
val store = MemoryStore("https://api.example.com")
val transport = anonymous.withSession(store)
```

Call the suspending `withSession` function from a coroutine and pass its result
to the generated SDK's `createClient(transport)` function. An empty store is
valid. Sign-in and other declared public calls send without credentials from
an empty store and use the current credentials when signed in. A protected
call from an empty store fails locally with `unauthenticated` and no HTTP status.
Store-read failures use `failed_precondition` unless the store already throws
a `ClientError`.

Successful sign-in, signup with session credentials, and refresh store those
credentials atomically. Successful `auth.logout` clears only the credentials
used by that call. The anonymous transport stays anonymous.
`withBearer(token)` creates a copy with a fixed bearer and no session refresh.
An origin mismatch is rejected before a network request.

Implement `SessionStore` for application-owned persistence. Its immutable
`origin` identifies the store's canonical origin. `read()` returns null only for
an absent session; failures must throw. `compareAndSet(expected, replacement)`
must compare the full record and apply the replacement atomically. A null
replacement deletes only the matching record. `SessionCredentials` preserves
the response's `access_token`, `refresh_token`, `expires_at`,
`refresh_expires_at`, `user_id`, and `session_id`; timestamps remain strings.
Never put credentials in logs. Credential and memory-store string representations
omit their contents.

A normal `invalid_token`/401 response permits one refresh and one replay of the
same serialized request. Other errors and refresh calls do not trigger nested
refresh. Calls sharing the **same store object** in one process share an in-flight
refresh, including explicit refresh of those credentials. Cancelling a waiting
call does not cancel the shared refresh. A refresh has a finite deadline based on
its initiating transport's request timeout. A failed refresh gets a separate
cleanup period with the same timeout so conditional session deletion is still
attempted after a network timeout. Refresh may therefore take about twice the
configured timeout; cleanup never retries the request. If cleanup also times
out, matching credentials remain stored but blocked.

A normal error envelope with HTTP 401 confirms refresh rejection, conditionally
clears the session, and preserves the original `OperationError`. A storage failure
while clearing that confirmed rejection uses `failed_precondition`, status 401,
and `outcomeUnknown = false`.

Other refresh failures block the old credentials and attempt to clear only the
matching record. Existing `ClientError` values are preserved; other failures use
`unauthenticated` with a received status, if any, and `outcomeUnknown = true`.
A cleanup failure never replaces the original uncertain refresh failure.
An uncertain refresh blocks anonymous calls after cleanup. Later calls with
those blocked credentials fail locally with
`unauthenticated`, `outcomeUnknown = false`, and no HTTP status. Rewriting the
same credentials or making another client does not lift the suspension. Installing a
fresh session with different credentials allows calls to proceed.
An older refresh cannot overwrite or clear a newer login, and its original
request is never replayed using that newer login.

Sharing persistence through different store objects, across processes, or across
separate runtime classloaders does not coordinate refresh. Suspension is kept in
memory while the store object lives and is not restored after process restart.
Persistent implementations need their own policy for that boundary. The JVM
device store coordinates file updates across processes. Share one store instance
for refresh coordination within a process.

## Offline reads on desktop and server JVMs

Attach a `DeviceStore` to the existing session transport for one app installation,
project, and environment:

```kotlin
import com.chickinfry.DeviceStore
import com.chickinfry.HttpTransport

val store = DeviceStore(origin, projectId, environment, appPrivateDirectory)
val client = createClient(HttpTransport(origin).withSession(store))
```

Use the same values after the app restarts. The directory is a `java.nio.file.Path`
for a private local POSIX directory. Its parent must already exist. The SDK
creates owner-only files and checks their permissions. The directory contains
session credentials and app data. Choose a device-local location under your app's
control and exclude it from shared storage, source control, and backups.

Generated reads declared with `method: GET` save validated results for the same
origin, project, environment, signed-in user, input, and generated contract. The
same typed read method returns the stored result during a connection failure
before an HTTP response. Check `result.metadata.fromCache` for the source and
`result.metadata.storedAt` for the UTC time it was stored. Reads always have
`metadata.pending == false`. Calls without a device session use the ordinary
online transport and have no storage timestamp. Stored results expire at the
last verified access credential's expiry. A server rejection or malformed
response is returned as an error.

`offline_cache_miss` means the device has no matching result.
`offline_unavailable` means the connection failed on an operation declared with
`offline: false`. Before retrying a write, check `ClientError.outcomeUnknown`.
If it is true, the server may already have applied the request.
`offline_storage_error` reports a device storage failure with a `reason` of
`capacity`, `corrupt`, `permission`, or `unavailable`.
`auth.logout` clears the local session and saved results before attempting server
logout. If the server rejects an expired access token, the SDK refreshes once
and uses the new credentials only to revoke that server session. A remote
failure can leave the server session active after local cleanup.
If device storage is unreadable, the SDK reports the local error. It needs a
readable session credential to revoke the server session.

### Android and other storage environments

Persistent offline reads with `DeviceStore` are supported only on local POSIX
JVM filesystems that meet its ownership, permissions, and file-operation
requirements. Android app-private storage is outside this support scope. On
the Android 14 emulator, attaching a store under `Context.noBackupFilesDir`
returns `offline_storage_error` with reason `permission` before sign-in or
any other network request. The app owns its private directory and Android
manages the ancestors. [Emulator check](../tests/android-device-store/README.md)

The SDK surfaces a storage error when it cannot attach a device store. Use
`HttpTransport(origin).withSession(MemoryStore(origin))` for an online session
without device persistence. Reads through that session have no cached result
to restore after connectivity loss or process restart. A new process starts
signed out and must sign in again before making protected calls.

## Transport failures and timeout

`HttpTransport(origin, timeout = 30_000)` takes one timeout in milliseconds.
The same limit covers the whole call, including queued requests, connection,
writing, and reading. The accepted range is 1 through 2,147,483,647.

`Transport` is the replaceable client interface. Remote failures use
`OperationError` with `code`, `status`, and a nullable `responseMessage`.
A validated server description is available through `responseMessage`, including
an empty string. The exception message stays diagnostic. Local failures use
`ClientError(code, status = null, outcomeUnknown = false)`. The local codes are
`invalid_argument`, `failed_precondition`, `resource_exhausted`,
`deadline_exceeded`, `canceled`, `unavailable`, `data_loss`, `unimplemented`,
`internal`, `unknown`, and `unauthenticated`. Only received HTTP statuses are
retained, including when a timeout happens after response headers. A timeout
before headers has no status. Caller coroutine cancellation continues to throw
`CancellationException`; a transport abort without caller cancellation uses
`ClientError("canceled")`.

Invalid origin, timeout, operation, input, or bearer arguments use
`invalid_argument`; an attached store with another origin uses
`failed_precondition`. Size limits use `resource_exhausted`; invalid responses
and redirects use `internal`. Fixed exception messages contain only the code
and a received status, never the original transport or storage exception text.
`outcomeUnknown` is false for failures proven to occur before transmission
and true when the server may have performed the operation. Business operations
are not automatically retried.

## Kotlin server context and errors

Read HTTP metadata through `context.request.method`, `context.request.path`,
and `context.request.headers`. Header lookup is case-insensitive. A server that
declares `API_KEY` can read it as `context.secrets.API_KEY`; reading a missing
or empty declared value produces `service_unavailable` (503).

Throw `com.chickinfry.server.OperationError(code, status, message, fields)`
for a public failure. The last two arguments are optional. Send validation
details as `FieldError(path, code)` entries for declared input paths under
`invalid_input`. The runtime discards invalid optional details independently.

## Kotlin server: unsupported text functions

Some Kotlin text functions cannot run in Chickinfry servers yet. If the server
build needs them, Chickinfry rejects it before starting or deploying it. Replace
the calls and rebuild; changing your handler's inputs does not fix the build.
This restriction applies to Kotlin/Wasm servers, not the JVM client transport.

| Function | Alternative |
| --- | --- |
| `padStart` | Add string prefixes in a loop, as in `padWithZeros` below. |
| `lowercase`, `uppercase` | For an ASCII-only domain, map letters using string slices. Use the opposite alphabet/range for uppercase. This does not replace Unicode case conversion. |
| `Regex` | For fixed formats, check length, separators, character ranges and numeric bounds directly. Keep every validation rule. |
| `StringBuilder.append(Char)` | Append a string slice: `builder.append(text.substring(index, index + 1))`. String append and concatenation remain usable. |

```kotlin
fun padWithZeros(value: String, width: Int): String {
    var result = value
    while (result.length < width) result = "0" + result
    return result
}

fun asciiLowercase(value: String): String = buildString {
    require(value.all { it.code < 128 })
    val alphabet = "abcdefghijklmnopqrstuvwxyz"
    for (index in value.indices) {
        val char = value[index]
        append(if (char in 'A'..'Z') alphabet.substring(char - 'A', char - 'A' + 1)
            else value.substring(index, index + 1))
    }
}
```

The server build checks these prefix and ASCII-lowercase examples along with its
database runtime. The runtime uses fixed-format validation for dates, timestamps
and UUIDs, including calendar and offset bounds.

Standard map and set construction can also retain unsupported text functions
through the collections' default formatting, even without an explicit `toString`
call. Generated database code avoids those paths internally. Keep application
logic on the generated typed rows and repositories; a custom collection or text
operation can still make a server build fail. These alternatives do not establish
support for other standard-library text functions.

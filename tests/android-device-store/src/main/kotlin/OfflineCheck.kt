package com.chickinfry.offlinecheck

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Process
import android.system.Os
import com.chickinfry.ClientError
import com.chickinfry.DeviceStore
import com.chickinfry.HttpTransport
import com.chickinfry.MemoryStore
import com.chickinfry.client.AuthLogoutInput
import com.chickinfry.client.AuthSigninInput
import com.chickinfry.client.ProbeReadInput
import com.chickinfry.client.createClient
import java.io.File
import kotlinx.coroutines.runBlocking

class OfflineCheck : Instrumentation() {
    private lateinit var args: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        args = arguments
        start()
    }

    override fun onStart() {
        val phase = requireNotNull(args.getString("phase"))
        val origin = requireNotNull(args.getString("origin"))
        val result = Bundle()
        result.putInt("pid", Process.myPid())
        try {
            runBlocking {
                val transport = HttpTransport(origin)
                val input = ProbeReadInput()
                if (phase == "online") {
                    val privateDir = targetContext.noBackupFilesDir
                    check(Os.stat(privateDir.path).st_uid == Process.myUid())
                    val directory = File(privateDir, "device")
                    val device = DeviceStore(origin, "android-device-store", "development", directory.toPath())
                    expect("offline_storage_error", "permission") { transport.withSession(device) }
                    check(!directory.exists())

                    val client = createClient(transport.withSession(MemoryStore(origin)))
                    client.auth.signin(AuthSigninInput(email = "fixture@example.test", password = "fixture password"))
                    val read = client.probe.read(input)
                    check(read.value == "saved" && !read.metadata.fromCache && !read.metadata.pending)
                    check(read.metadata.storedAt == null)
                    client.auth.logout(AuthLogoutInput())
                    expect("unauthenticated") { client.probe.read(input) }
                } else {
                    check(phase == "disconnected")
                    val client = createClient(transport.withSession(MemoryStore(origin)))
                    expect("unauthenticated") { client.probe.read(input) }
                }
            }
            result.putString("stream", "\nPASS $phase\n")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Exception) {
            result.putString("stream", "\nFAIL $phase ${failure.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private suspend fun expect(code: String, reason: String? = null, call: suspend () -> Unit) {
        try {
            call()
            error("Expected $code")
        } catch (failure: ClientError) {
            check(failure.code == code && failure.reason == reason && failure.status == null) {
                "Expected $code ($reason) locally, got ${failure.code} (${failure.reason}), status ${failure.status}"
            }
        }
    }
}

package com.chickinfry.offlinecheck

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Process
import android.system.Os
import com.chickinfry.ClientError
import com.chickinfry.HttpTransport
import com.chickinfry.client.AuthLogoutInput
import com.chickinfry.client.AuthSendVerificationEmailInput
import com.chickinfry.client.AuthSignupInput
import com.chickinfry.client.AuthVerifyEmailInput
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
                val privateDir = targetContext.noBackupFilesDir
                check(Os.stat(privateDir.path).st_uid == Process.myUid())
                val directory = File(privateDir, "chickinfry")
                val client = createClient(HttpTransport(origin))
                val signup = AuthSignupInput(email = "fixture@example.test", password = "fixture password")
                when (phase) {
                    "signup" -> {
                        check(client.auth.signup(signup).accepted)
                        val stored = directory.listFiles()!!.single { it.extension == "json" }.readBytes()
                        check(!stored.toString(Charsets.UTF_8).contains("fixture@example.test"))
                    }
                    "resume" -> {
                        check(client.auth.sendVerificationEmail(AuthSendVerificationEmailInput()).accepted)
                        check(client.auth.verifyEmail(AuthVerifyEmailInput(code = "123456")).emailVerified)
                        val read = client.probe.read(ProbeReadInput())
                        check(read.value == "saved")
                    }
                    "start-two" -> {
                        check(client.auth.signup(signup).accepted)
                        check(client.auth.signup(signup).accepted)
                    }
                    "logout" -> {
                        expect("invalid_argument") { client.auth.sendVerificationEmail(AuthSendVerificationEmailInput()) }
                        expect("invalid_argument") { client.auth.verifyEmail(AuthVerifyEmailInput(code = "123456")) }
                        client.auth.logout(AuthLogoutInput())
                    }
                    "disconnected" -> {
                        expect("invalid_argument") { client.auth.sendVerificationEmail(AuthSendVerificationEmailInput()) }
                        expect("unauthenticated") { client.probe.read(ProbeReadInput()) }
                    }
                    else -> error("Unknown phase")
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

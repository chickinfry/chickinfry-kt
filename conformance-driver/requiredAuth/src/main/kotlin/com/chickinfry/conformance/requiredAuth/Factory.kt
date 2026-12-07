package com.chickinfry.conformance.requiredAuth

import com.chickinfry.ClientError
import com.chickinfry.Transport
import com.chickinfry.client.*
import com.chickinfry.conformance.*
import kotlinx.serialization.json.*

class Factory : BridgeFactory {
    override fun create(transport: Transport): Bridge = TypedBridge(createClient(transport))
}

private class TypedBridge(private val client: Client) : Bridge {
    override suspend fun call(operation: String, input: JsonObject): JsonObject = when (operation) {
        "auth.signup" -> {
            input.fields(setOf("email", "password"))
            val output = client.auth.signup(AuthSignupInput(email = input.string("email"), password = input.string("password")))
            buildJsonObject { put("accepted", output.accepted); put("attempt", output.attempt) }
        }
        "auth.send_verification_email" -> {
            input.fields(emptySet(), setOf("attempt", "email"))
            if ("attempt" in input && "email" in input) throw ClientError("invalid_argument")
            val target = when {
                "attempt" in input -> AuthSendVerificationEmailInputTargetChoice.Attempt(input.string("attempt"))
                "email" in input -> AuthSendVerificationEmailInputTargetChoice.Email(input.string("email"))
                else -> null
            }
            val output = client.auth.sendVerificationEmail(AuthSendVerificationEmailInput(target = target))
            buildJsonObject { put("accepted", output.accepted) }
        }
        "auth.verify_email" -> {
            input.fields(setOf("code"), setOf("attempt", "email"))
            if ("attempt" in input && "email" in input) throw ClientError("invalid_argument")
            val target = when {
                "attempt" in input -> AuthVerifyEmailInputTargetChoice.Attempt(input.string("attempt"))
                "email" in input -> AuthVerifyEmailInputTargetChoice.Email(input.string("email"))
                else -> null
            }
            val output = client.auth.verifyEmail(AuthVerifyEmailInput(code = input.string("code"), target = target))
            buildJsonObject {
                put("access_token", output.accessToken); put("refresh_token", output.refreshToken)
                put("expires_at", output.expiresAt); put("refresh_expires_at", output.refreshExpiresAt)
                put("user_id", output.userId); put("session_id", output.sessionId); put("email_verified", output.emailVerified)
            }
        }
        "auth.logout" -> {
            input.fields(emptySet())
            val output = client.auth.logout(AuthLogoutInput())
            buildJsonObject { put("status", output.status) }
        }
        "auth.signin" -> {
            input.fields(setOf("email", "password"))
            val output = client.auth.signin(AuthSigninInput(email = input.string("email"), password = input.string("password")))
            buildJsonObject {
                put("access_token", output.accessToken); put("refresh_token", output.refreshToken)
                put("expires_at", output.expiresAt); put("refresh_expires_at", output.refreshExpiresAt)
                put("user_id", output.userId); put("session_id", output.sessionId); put("email_verified", output.emailVerified)
            }
        }
        else -> throw DriverFailure("unimplemented")
    }
}

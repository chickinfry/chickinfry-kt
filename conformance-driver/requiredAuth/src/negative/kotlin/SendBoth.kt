import com.chickinfry.client.AuthSendVerificationEmailInput
fun invalidResend() = AuthSendVerificationEmailInput(attempt = "synthetic", email = "person@example.test")

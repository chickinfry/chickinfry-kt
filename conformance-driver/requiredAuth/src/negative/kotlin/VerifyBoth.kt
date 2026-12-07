import com.chickinfry.client.AuthVerifyEmailInput
fun invalidVerification() = AuthVerifyEmailInput(code = "123456", attempt = "synthetic", email = "person@example.test")

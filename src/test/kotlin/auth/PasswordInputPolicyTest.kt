package com.example.auth

import com.example.api.ApiException
import com.example.persistence.DatabaseRuntime
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PasswordInputPolicyTest {
    @Test
    fun `registration accepts exact Unicode boundaries and preserves raw input`() = runBlocking {
        for (password in listOf("a".repeat(8), "a".repeat(16), "😀".repeat(8), "😀".repeat(16), "  secret  ")) {
            val hasher = RecordingHasher()
            var writes = 0
            registration(hasher) { writes++ }.register(request(password))
            assertEquals(listOf(password), hasher.received)
            assertEquals(1, writes)
        }
    }

    @Test
    fun `registration rejects invalid lengths before hashing or persistence`() = runBlocking {
        for (password in listOf("", "a".repeat(7), "a".repeat(17), "😀".repeat(7), "😀".repeat(17))) {
            val hasher = RecordingHasher()
            val service = registration(hasher) { error("Must not persist") }
            val failure = assertFailsWith<ApiException> { service.register(request(password)) }
            assertEquals(HttpStatusCode.UnprocessableEntity, failure.status)
            assertEquals("INVALID_FIELD", failure.code)
            assertEquals(emptyList(), hasher.received)
        }
    }

    @Test
    fun `login bounds preserve current password minimum and raw Unicode`() = runBlocking {
        for (password in listOf("a", " ", "a".repeat(16), "😀".repeat(16), "", "a".repeat(17), "😀".repeat(17))) {
            val hasher = RecordingHasher()
            var reads = 0
            val repository = object : LoginRepository {
                override suspend fun findCredential(phone: String): LoginCredential? { reads++; return null }
                override suspend fun createSession(session: NewLoginSession): UserSelf = error("Must not create a session")
            }
            val service = LoginService(repository, PasswordHashingWork(hasher), issuer)
            val failure = assertFailsWith<ApiException> { service.login(LoginRequest("+7 999 000 00 01", password)) }
            assertEquals(HttpStatusCode.Unauthorized, failure.status)
            assertEquals("INVALID_CREDENTIALS", failure.code)
            val accepted = password.isNotEmpty() && password.codePointCount(0, password.length) <= 16
            assertEquals(if (accepted) 1 else 0, reads)
            assertEquals(if (accepted) listOf(password) else emptyList(), hasher.received)
        }
    }

    @Test
    fun `password change rejects both invalid fields before database or hashing`() = runBlocking {
        val hasher = RecordingHasher()
        val database = object : DatabaseRuntime {
            override suspend fun isReady() = true
            override fun close() = Unit
        }
        val service = ProfileService(database, PasswordHashingWork(hasher))
        val identity = SessionIdentity(UUID.randomUUID(), UUID.randomUUID(), 0)
        for (request in listOf(
            ChangePasswordRequest("", "valid-password"),
            ChangePasswordRequest("a".repeat(17), "valid-password"),
            ChangePasswordRequest("😀".repeat(17), "valid-password"),
            ChangePasswordRequest("current", "a".repeat(7)),
            ChangePasswordRequest("current", "a".repeat(17)),
            ChangePasswordRequest("current", "😀".repeat(17)),
        )) {
            val failure = assertFailsWith<ApiException> { service.changePassword(identity, request) }
            assertEquals(HttpStatusCode.UnprocessableEntity, failure.status)
            assertEquals("INVALID_FIELD", failure.code)
        }
        assertEquals(emptyList(), hasher.received)
    }

    private val issuer = TokenIssuer { _, _, _, _, _ -> "synthetic-token" }
    private fun request(password: String) = RegisterRequest("+7 999 000 00 01", password, "Test", 24, "v1")
    private fun registration(hasher: PasswordHasher, write: suspend (NewRegistration) -> Unit) = RegistrationService(
        ActivePrivacyPolicy("v1"), PasswordHashingWork(hasher), RegistrationRepository { write(it) }, issuer,
    )

    private class RecordingHasher : PasswordHasher {
        val received = mutableListOf<String>()
        override fun hash(password: String): String { received += password; return "synthetic-hash" }
        override fun verify(password: String, encodedHash: String): Boolean { received += password; return false }
        override fun needsRehash(encodedHash: String) = false
        override fun verifyUnknown(password: String) { received += password }
    }
}

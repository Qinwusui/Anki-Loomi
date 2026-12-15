package com.anki.loomi.network

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest

class RotationTest {
    private val original = Session(User("me"), "sid", "old", "before", 1)
    private val updated = original.copy(accessToken = "new", refreshToken = "after", expiresAt = Long.MAX_VALUE)
    private class Memory(start: Session) : Vault {
        override val session = MutableStateFlow<Session?>(start)
        override suspend fun save(session: Session?) { this.session.value = session }
        override suspend fun deviceId(): String = "device"
        override suspend fun passphrase(): ByteArray = error("unused")
    }

    @Test fun concurrentRefreshAndLate401UseOneExchange() = runTest {
        val vault = Memory(original)
        var calls = 0
        val rotation = Rotation(vault) {
            calls++
            assertEquals("before", it.refreshToken)
            assertEquals("device", it.deviceId)
            delay(100)
            updated
        }
        val requests = List(80) { async { rotation.token() } }
        assertTrue(requests.awaitAll().all { it == updated })
        assertEquals(updated, rotation.token(original))
        assertEquals("after", vault.session.value?.refreshToken)
        assertEquals(1, calls)
    }

    @Test fun unauthorizedErasesBothAndKickCannotEraseNextSession() = runTest {
        val vault = Memory(original)
        val rotation = Rotation(vault) { throw RequestFailure(401, "invalid") }
        try { rotation.token(); fail() } catch (_: RequestFailure) { assertNull(vault.session.value) }
        val other = updated.copy(sessionId = "other")
        rotation.install(other)
        rotation.kick(original.sessionId)
        assertEquals(other, vault.session.value)
        try { rotation.token(original); fail() } catch (_: RequestFailure) { assertEquals(other, vault.session.value) }
        rotation.kick(other.sessionId)
        assertNull(vault.session.value)
    }

    @Test fun temporaryFailureDoesNotEraseCredentials() = runTest {
        val vault = Memory(original)
        val rotation = Rotation(vault) { throw RequestFailure(503, "temporary") }
        try { rotation.token(); fail() } catch (_: RequestFailure) { assertEquals(original, vault.session.value) }
    }
}

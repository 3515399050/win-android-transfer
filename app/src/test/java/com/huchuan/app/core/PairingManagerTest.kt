package com.huchuan.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingManagerTest {
    @Test
    fun pairWithValidCodeAndTokenCreatesActiveSession() {
        val manager = PairingManager()
        val pin = manager.pinCode
        assertEquals(6, pin.length)
        assertTrue(pin.all { it.isDigit() })

        val codeResult = manager.pairWithCode(pin)
        assertTrue(codeResult is PairResult.Success)
        assertTrue(manager.isValidSession((codeResult as PairResult.Success).sessionToken))

        val tokenResult = manager.pairWithToken(manager.qrToken)
        assertTrue(tokenResult is PairResult.Success)
        assertTrue(manager.isValidSession((tokenResult as PairResult.Success).sessionToken))
        assertFalse(manager.isValidSession("unknown-token"))
    }

    @Test
    fun locksOutAfterMaxFailedAttemptsAndRecoversAfterTimeout() {
        var now = 1_000L
        val manager = PairingManager(maxFailures = 3, lockoutMs = 10_000L, clockMs = { now })

        assertEquals(PairResult.Invalid, manager.pairWithCode("000000".takeIf { it != manager.pinCode } ?: "111111"))
        assertEquals(PairResult.Invalid, manager.pairWithCode("222222".takeIf { it != manager.pinCode } ?: "333333"))
        val third = manager.pairWithCode("444444".takeIf { it != manager.pinCode } ?: "555555")
        assertTrue(third is PairResult.Locked)
        assertEquals(10, (third as PairResult.Locked).retryAfterSec)

        // Even correct PIN is rejected while locked
        assertTrue(manager.pairWithCode(manager.pinCode) is PairResult.Locked)

        // After lockout window expires, correct PIN works again
        now += 10_000L
        assertTrue(manager.pairWithCode(manager.pinCode) is PairResult.Success)
    }

    @Test
    fun resetRotatesTokensAndClearsSessions() {
        val manager = PairingManager()
        val oldToken = manager.qrToken
        val session = (manager.pairWithCode(manager.pinCode) as PairResult.Success).sessionToken
        assertTrue(manager.isValidSession(session))

        manager.reset()
        assertFalse(manager.isValidSession(session))
        assertNotEquals(oldToken, manager.qrToken)
    }

    @Test
    fun persistsTrustedSessionHashesAcrossRestartsAndRotateCodes() {
        var savedHashes = emptySet<String>()
        val fakeStore = object : SessionHashStore {
            override fun load(): Set<String> = savedHashes
            override fun save(hashes: Set<String>) {
                savedHashes = hashes
            }
        }

        val first = PairingManager(sessionStore = fakeStore)
        val session = (first.pairWithCode(first.pinCode) as PairResult.Success).sessionToken
        assertEquals(1, savedHashes.size)
        // Only hash should be stored, never the raw session token
        assertFalse(session in savedHashes)

        // rotateCodes keeps trusted browser sessions intact
        val oldQr = first.qrToken
        first.rotateCodes()
        assertNotEquals(oldQr, first.qrToken)
        assertTrue(first.isValidSession(session))

        // New instance simulating app/service restart restores trusted sessions
        val restarted = PairingManager(sessionStore = fakeStore)
        assertTrue(restarted.isValidSession(session))
        assertEquals(1, restarted.trustedSessionCount())

        // reset revokes all persisted sessions
        restarted.reset()
        assertFalse(restarted.isValidSession(session))
        assertEquals(0, savedHashes.size)
    }
}

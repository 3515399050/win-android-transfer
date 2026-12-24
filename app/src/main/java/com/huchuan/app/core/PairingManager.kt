package com.huchuan.app.core

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

sealed interface PairResult {
    data class Success(val sessionToken: String) : PairResult
    data object Invalid : PairResult
    data class Locked(val retryAfterSec: Int) : PairResult
}

class PairingManager(
    private val maxFailures: Int = 5,
    private val lockoutMs: Long = 15_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val random = SecureRandom()
    private val sessions = ConcurrentHashMap.newKeySet<String>()
    private val lock = Any()

    @Volatile
    var pinCode: String = generatePin()
        private set

    @Volatile
    var qrToken: String = generateToken(18)
        private set

    private var failedAttempts: Int = 0
    private var lockedUntilMs: Long = 0L

    fun reset() {
        synchronized(lock) {
            sessions.clear()
            pinCode = generatePin()
            qrToken = generateToken(18)
            failedAttempts = 0
            lockedUntilMs = 0L
        }
    }

    fun pairWithCode(code: String): PairResult = synchronized(lock) {
        checkLock()?.let { return it }
        val normalized = code.trim()
        if (normalized.length == 6 && constantTimeEquals(normalized, pinCode)) {
            onSuccess()
        } else {
            onFailure()
        }
    }

    fun pairWithToken(token: String): PairResult = synchronized(lock) {
        checkLock()?.let { return it }
        val normalized = token.trim()
        if (normalized.isNotEmpty() && constantTimeEquals(normalized, qrToken)) {
            onSuccess()
        } else {
            onFailure()
        }
    }

    fun isValidSession(token: String?): Boolean {
        if (token.isNullOrBlank()) return false
        return token in sessions
    }

    private fun checkLock(): PairResult.Locked? {
        val now = clockMs()
        if (now < lockedUntilMs) {
            val remaining = ((lockedUntilMs - now + 999L) / 1000L).toInt().coerceAtLeast(1)
            return PairResult.Locked(remaining)
        }
        return null
    }

    private fun onSuccess(): PairResult.Success {
        failedAttempts = 0
        lockedUntilMs = 0L
        val session = generateToken(32)
        sessions.add(session)
        return PairResult.Success(session)
    }

    private fun onFailure(): PairResult {
        failedAttempts++
        if (failedAttempts >= maxFailures) {
            failedAttempts = 0
            lockedUntilMs = clockMs() + lockoutMs
            val sec = ((lockoutMs + 999L) / 1000L).toInt().coerceAtLeast(1)
            return PairResult.Locked(sec)
        }
        return PairResult.Invalid
    }

    private fun generatePin(): String {
        val number = random.nextInt(1_000_000)
        return number.toString().padStart(6, '0')
    }

    private fun generateToken(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8),
        )
    }
}

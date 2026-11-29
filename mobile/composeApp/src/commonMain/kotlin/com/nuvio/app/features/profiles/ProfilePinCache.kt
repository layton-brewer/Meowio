package com.nuvio.app.features.profiles

import kotlin.random.Random
import kotlinx.serialization.Serializable

@Serializable
internal data class CachedProfilePinPayload(
    val salt: String,
    val digest: String,
    val profileUpdatedAt: String = "",
    // Offline checks are limited like the server's: wrong PINs lock the profile for a while.
    val failedAttempts: Int = 0,
    val lockedUntilEpochMs: Long = 0L,
)

/** Lockout after [failedAttempts] wrong offline PINs: none for the first 4, then 30 s doubling, at most 1 hour. */
internal fun offlinePinLockoutMs(failedAttempts: Int): Long {
    if (failedAttempts < 5) return 0L
    val doublings = (failedAttempts - 5).coerceAtMost(7)
    return (30_000L shl doublings).coerceAtMost(3_600_000L)
}

@OptIn(kotlin.time.ExperimentalTime::class)
internal fun pinClockNowMs(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

internal fun generateProfilePinSalt(): String {
    val first = Random.nextLong().toULong().toString(16)
    val second = Random.nextLong().toULong().toString(16)
    return "$first$second"
}

internal fun hashProfilePin(profileIndex: Int, salt: String, pin: String): String =
    ProfilePinCrypto.sha256Hex("profile:$profileIndex:$salt:$pin")
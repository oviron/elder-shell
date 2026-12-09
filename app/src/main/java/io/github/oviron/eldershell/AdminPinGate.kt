package io.github.oviron.eldershell

import android.content.Context
import android.content.SharedPreferences

/** Persistent state of the admin PIN gate; implemented by SharedPreferences on device, in memory in tests. */
internal interface PinGateStore {
    val failures: Int
    val lockedUntilEpochMs: Long
    fun save(failures: Int, lockedUntilEpochMs: Long)
}

internal class SharedPrefsPinGateStore(private val prefs: SharedPreferences) : PinGateStore {
    override val failures: Int get() = prefs.getInt(KEY_FAILURES, 0)
    override val lockedUntilEpochMs: Long get() = prefs.getLong(KEY_LOCKED_UNTIL, 0)

    override fun save(failures: Int, lockedUntilEpochMs: Long) {
        // commit(): the lockout must survive an immediate process kill (force-stop, crash, reboot).
        prefs.edit().putInt(KEY_FAILURES, failures).putLong(KEY_LOCKED_UNTIL, lockedUntilEpochMs).commit()
    }

    private companion object {
        const val KEY_FAILURES = "failures"
        const val KEY_LOCKED_UNTIL = "lockedUntilEpochMs"
    }
}

internal sealed interface PinAttempt {
    data object Accepted : PinAttempt
    data class Rejected(val failures: Int, val lockedUntilEpochMs: Long) : PinAttempt
    data class Locked(val lockedUntilEpochMs: Long) : PinAttempt
}

/**
 * Admin PIN check with a persistent, escalating lockout, independent of Compose state so that closing
 * the dialog or restarting the process does not reset it.
 *
 * Lockout ladder after a failed attempt: 3–4 failures → 30 s, 5–6 → 5 min, 7+ → 15 min.
 * A successful entry resets the counter. Attempts during a lockout are not verified and not counted.
 */
internal class AdminPinGate(
    private val store: PinGateStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val verifier: (CharArray, String) -> Boolean = ::verifyPin
) {
    /**
     * Remaining lockout in ms, or 0. A lockout further away than the maximum (clock moved back) is capped.
     * Not synchronized: the UI polls it every second and must not wait for a PBKDF2 run in [attempt].
     */
    fun remainingLockMs(now: Long = clock()): Long {
        val remaining = store.lockedUntilEpochMs - now
        return remaining.coerceIn(0, MAX_LOCK_MS)
    }

    /** Verifies [pin] (always wiped afterwards). Slow (PBKDF2): call off the main thread. */
    @Synchronized
    fun attempt(pin: CharArray, encodedHash: String): PinAttempt {
        val now = clock()
        val remaining = remainingLockMs(now)
        if (remaining > 0) {
            pin.fill('\u0000')
            return PinAttempt.Locked(now + remaining)
        }
        if (verifier(pin, encodedHash)) {
            store.save(0, 0)
            return PinAttempt.Accepted
        }
        pin.fill('\u0000')
        val failures = (store.failures + 1).coerceAtMost(MAX_COUNTED_FAILURES)
        val lock = lockDurationMs(failures)
        val lockedUntil = if (lock > 0) now + lock else 0
        store.save(failures, lockedUntil)
        return PinAttempt.Rejected(failures, lockedUntil)
    }

    companion object {
        const val MAX_LOCK_MS = 15 * 60_000L
        private const val MAX_COUNTED_FAILURES = 1_000

        fun lockDurationMs(failures: Int): Long = when {
            failures >= 7 -> MAX_LOCK_MS
            failures >= 5 -> 5 * 60_000L
            failures >= 3 -> 30_000L
            else -> 0L
        }

        fun forDevice(context: Context): AdminPinGate = AdminPinGate(SharedPrefsPinGateStore(
            context.createDeviceProtectedStorageContext().getSharedPreferences("admin_pin", Context.MODE_PRIVATE)
        ))
    }
}

/**
 * Remote config always wins. Only the pilotDebug build carries a fallback test PIN (2468) in BuildConfig;
 * for every other variant PILOT_ADMIN_PIN_HASH is empty, so an empty adminPinHash keeps the gate closed.
 */
internal fun effectiveAdminPinHash(config: ElderConfig, pilotFallback: String = BuildConfig.PILOT_ADMIN_PIN_HASH): String =
    config.adminPinHash.ifBlank { pilotFallback }

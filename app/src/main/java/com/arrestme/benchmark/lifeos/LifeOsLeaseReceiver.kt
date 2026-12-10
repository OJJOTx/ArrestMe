package com.arrestme.benchmark.lifeos

import android.os.SystemClock
import java.security.SecureRandom

/**
 * Isolated LifeOS Focus Lease Receiver (Stage F2 / G2).
 *
 * Non-negotiable safety invariants:
 * 1. Remote focus control is OFF by default (`featureEnabled == false`) until native
 *    Redmi Note 10S safety gates pass.
 * 2. Uses ONLY Android's monotonic `elapsedRealtime()` clock for poll RTT and lease expiry.
 * 3. Every poll generates a fresh single-use 32-byte random hex nonce; max poll RTT is 15s.
 * 4. Granted lease is strictly clamped to `<= 120s` minus full poll RTT age.
 * 5. Receipts and terminal tombstones (`manual_stop`, `revoked`) are persisted in Room
 *    (`lifeos_focus_tombstones`) so they survive process death and reboot.
 * 6. NEVER modifies, pauses, or stops unrelated ArrestMe self/partner/mutual sessions.
 * 7. Local Emergency Stop immediately revokes any active LifeOS lease and requires explicit
 *    manual re-arm + a brand new session ID.
 */
data class LifeOsLeaseCommand(
    val commandId: String,
    val action: String, // "focus.apply" | "focus.release"
    val sessionId: String,
    val peerId: String,
    val grantEpoch: String,
    val grantRevision: Long,
    val focusRevision: Long,
    val nonce: String,
    val leaseSeconds: Long
)

data class ActiveLifeOsLease(
    val sessionId: String,
    val commandId: String,
    val focusRevision: Long,
    val expiresAtElapsedMs: Long
)

sealed class LeaseDecision {
    data class Applied(val lease: ActiveLifeOsLease) : LeaseDecision()
    data class Released(val sessionId: String) : LeaseDecision()
    data class Rejected(val reason: String) : LeaseDecision()
}

class LifeOsLeaseReceiver(
    private val dao: LifeOsSyncDao,
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val utcNowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val secureRandom = SecureRandom()

    @Volatile
    private var outstandingNonce: String? = null

    @Volatile
    private var outstandingPollSentElapsedMs: Long = 0L

    @Volatile
    private var activeLease: ActiveLifeOsLease? = null

    /**
     * Generates a fresh single-use poll nonce bound to the current monotonic timestamp.
     */
    fun beginPoll(): Pair<String, Long> {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        val nonce = bytes.joinToString("") { "%02x".format(it) }
        val sentElapsed = elapsedRealtimeProvider()
        outstandingNonce = nonce
        outstandingPollSentElapsedMs = sentElapsed
        return nonce to sentElapsed
    }

    /**
     * Evaluates an incoming LifeOS lease command strictly against feature flag,
     * local emergency stop, unrelated ArrestMe session conflict, single-use nonce,
     * max poll RTT age (15s), persistent Room tombstones, and max lease clamp (120s).
     */
    suspend fun evaluateCommand(
        cmd: LifeOsLeaseCommand,
        expectedPeerId: String,
        expectedEpoch: String,
        expectedGrantRevision: Long,
        featureEnabled: Boolean,
        localEmergencyStopActive: Boolean,
        hasUnrelatedArrestMeSession: Boolean
    ): LeaseDecision {
        val nowElapsed = elapsedRealtimeProvider()
        val nowUtc = utcNowProvider()

        if (!featureEnabled) {
            return LeaseDecision.Rejected("feature_disabled")
        }
        if (localEmergencyStopActive) {
            activeLease = null
            return LeaseDecision.Rejected("manual_stop")
        }
        if (cmd.peerId != expectedPeerId ||
            cmd.grantEpoch != expectedEpoch ||
            cmd.grantRevision != expectedGrantRevision
        ) {
            return LeaseDecision.Rejected("grant_mismatch")
        }

        // Verify single-use poll nonce & consume immediately
        val expectedNonce = outstandingNonce
        val pollSentElapsed = outstandingPollSentElapsedMs
        outstandingNonce = null
        if (expectedNonce == null || expectedNonce != cmd.nonce) {
            return LeaseDecision.Rejected("nonce_mismatch")
        }
        val pollRttMs = nowElapsed - pollSentElapsed
        if (pollRttMs < 0L || pollRttMs > MAX_POLL_RTT_MS) {
            return LeaseDecision.Rejected("stale")
        }

        // Duplicate command ID NEVER extends or re-applies a lease (persisted in Room!)
        val existingCmd = dao.getTombstone(cmd.commandId)
        if (existingCmd != null) {
            return LeaseDecision.Rejected("duplicate_command")
        }

        // Terminal session tombstone (emergency stop / revoke) blocks late renewals permanently
        val terminal = dao.getTerminalSessionTombstone(cmd.sessionId)
        if (terminal != null) {
            return LeaseDecision.Rejected("revoked_or_stopped")
        }

        return when (cmd.action) {
            "focus.release" -> {
                val cur = activeLease
                if (cur != null && cur.sessionId == cmd.sessionId) {
                    activeLease = null
                }
                dao.upsertTombstone(
                    LifeOsFocusTombstoneEntity(
                        commandId = cmd.commandId,
                        sessionId = cmd.sessionId,
                        status = "released",
                        leaseExpiresElapsedMs = nowElapsed,
                        recordedUtcMs = nowUtc
                    )
                )
                LeaseDecision.Released(cmd.sessionId)
            }
            "focus.apply" -> {
                if (hasUnrelatedArrestMeSession) {
                    return LeaseDecision.Rejected("conflict_existing_arrestme_session")
                }
                val rawLeaseMs = (cmd.leaseSeconds.coerceIn(0L, MAX_LEASE_SECONDS)) * 1000L
                val remainingMs = rawLeaseMs - pollRttMs
                if (remainingMs <= 0L) {
                    return LeaseDecision.Rejected("expired")
                }
                val expiresAt = nowElapsed + remainingMs
                val next = ActiveLifeOsLease(
                    sessionId = cmd.sessionId,
                    commandId = cmd.commandId,
                    focusRevision = cmd.focusRevision,
                    expiresAtElapsedMs = expiresAt
                )
                activeLease = next
                dao.upsertTombstone(
                    LifeOsFocusTombstoneEntity(
                        commandId = cmd.commandId,
                        sessionId = cmd.sessionId,
                        status = "applied",
                        leaseExpiresElapsedMs = expiresAt,
                        recordedUtcMs = nowUtc
                    )
                )
                LeaseDecision.Applied(next)
            }
            else -> LeaseDecision.Rejected("unsupported_action")
        }
    }

    /**
     * Checks expiration at enforcement decision time rather than relying solely on background timers.
     */
    fun currentValidLease(): ActiveLifeOsLease? {
        val cur = activeLease ?: return null
        if (elapsedRealtimeProvider() >= cur.expiresAtElapsedMs) {
            activeLease = null
            return null
        }
        return cur
    }

    /**
     * Immediate local Emergency Stop: invalidates outstanding poll nonce, clears active lease,
     * and persists a terminal tombstone in Room so late renewals cannot re-arm this session.
     */
    suspend fun triggerLocalEmergencyStop(): String? {
        outstandingNonce = null
        val stopped = activeLease
        activeLease = null
        if (stopped != null) {
            dao.upsertTombstone(
                LifeOsFocusTombstoneEntity(
                    commandId = "emergency-stop:${stopped.sessionId}:${utcNowProvider()}",
                    sessionId = stopped.sessionId,
                    status = "manual_stop",
                    leaseExpiresElapsedMs = elapsedRealtimeProvider(),
                    recordedUtcMs = utcNowProvider()
                )
            )
        }
        return stopped?.sessionId
    }

    companion object {
        const val MAX_POLL_RTT_MS = 15_000L
        const val MAX_LEASE_SECONDS = 120L
    }
}

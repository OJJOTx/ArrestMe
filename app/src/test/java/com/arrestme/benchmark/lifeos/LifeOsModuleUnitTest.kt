package com.arrestme.benchmark.lifeos

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LifeOsModuleUnitTest {

    @Test
    fun canonicalJsonAndDigestMatchesCrossLanguageGoldenVector() {
        // Must match Rust `lifeos-contracts::canonical_json_and_digest_matches_cross_language_golden_vector`
        // and TypeScript `canonicalJson` golden vector!
        val payload = buildJsonObject {
            put("z", JsonPrimitive(1))
            put(
                "a",
                buildJsonObject {
                    put("d", JsonPrimitive("hello"))
                    put("b", JsonArray(listOf(JsonPrimitive(3), JsonPrimitive(2))))
                }
            )
            put("m", JsonPrimitive(true))
        }
        val canonical = LifeOsCanonicalJson.canonicalize(payload)
        assertEquals("""{"a":{"b":[3,2],"d":"hello"},"m":true,"z":1}""", canonical)
        val digest = LifeOsCanonicalJson.sha256Hex(payload)
        assertEquals(64, digest.length)
        assertEquals(LifeOsCanonicalJson.sha256HexString(canonical), digest)
    }

    @Test
    fun exactAckMatcherRejectsPartialOrMismatchedCommit() {
        val head = LifeOsOutboxEntity(
            seq = 1L,
            opId = "op-1",
            peerId = "peer-1",
            epoch = "epoch-1",
            revision = 1L,
            kind = "open",
            bodyJson = "{}",
            digest = "a".repeat(64),
            byteSize = 2,
            createdUtcMs = 1_000L
        )
        val goodAck = buildJsonObject {
            put("peer", JsonPrimitive("peer-1"))
            put("epoch", JsonPrimitive("epoch-1"))
            put("revision", JsonPrimitive(1L))
            put("seq", JsonPrimitive(1L))
            put("op_id", JsonPrimitive("op-1"))
            put("digest", JsonPrimitive("a".repeat(64)))
        }
        assertTrue(LifeOsOutboxStore.matchesExactAck(head, goodAck))

        val wrongDigestAck = buildJsonObject {
            put("peer", JsonPrimitive("peer-1"))
            put("epoch", JsonPrimitive("epoch-1"))
            put("revision", JsonPrimitive(1L))
            put("seq", JsonPrimitive(1L))
            put("op_id", JsonPrimitive("op-1"))
            put("digest", JsonPrimitive("b".repeat(64)))
        }
        assertFalse(LifeOsOutboxStore.matchesExactAck(head, wrongDigestAck))
    }

    @Test
    fun leaseReceiverEnforcesDisabledDefaultNonceClampTombstoneAndIsolation() = runTest {
        val fakeDao = InMemoryLifeOsDao()
        var nowElapsed = 10_000L
        var nowUtc = 1_760_000_000_000L
        val receiver = LifeOsLeaseReceiver(
            dao = fakeDao,
            elapsedRealtimeProvider = { nowElapsed },
            utcNowProvider = { nowUtc }
        )

        val (nonce1, _) = receiver.beginPoll()
        nowElapsed += 2_000L // 2s RTT

        val cmd = LifeOsLeaseCommand(
            commandId = "cmd-1",
            action = "focus.apply",
            sessionId = "sess-1",
            peerId = "peer-1",
            grantEpoch = "epoch-1",
            grantRevision = 1L,
            focusRevision = 1L,
            nonce = nonce1,
            leaseSeconds = 300L // attempts to exceed 120s max
        )

        // 1. Disabled by default -> rejected
        val disabledRes = receiver.evaluateCommand(
            cmd = cmd,
            expectedPeerId = "peer-1",
            expectedEpoch = "epoch-1",
            expectedGrantRevision = 1L,
            featureEnabled = false,
            localEmergencyStopActive = false,
            hasUnrelatedArrestMeSession = false
        )
        assertEquals(LeaseDecision.Rejected("feature_disabled"), disabledRes)

        // 2. Unrelated ArrestMe session active -> conflict rejected (never touches existing ArrestMe session)
        val (nonce2, _) = receiver.beginPoll()
        nowElapsed += 1_000L
        val conflictRes = receiver.evaluateCommand(
            cmd = cmd.copy(nonce = nonce2),
            expectedPeerId = "peer-1",
            expectedEpoch = "epoch-1",
            expectedGrantRevision = 1L,
            featureEnabled = true,
            localEmergencyStopActive = false,
            hasUnrelatedArrestMeSession = true
        )
        assertEquals(LeaseDecision.Rejected("conflict_existing_arrestme_session"), conflictRes)

        // 3. Valid apply clamps lease to <= 120s minus poll RTT
        val (nonce3, _) = receiver.beginPoll()
        nowElapsed += 3_000L
        val applied = receiver.evaluateCommand(
            cmd = cmd.copy(nonce = nonce3),
            expectedPeerId = "peer-1",
            expectedEpoch = "epoch-1",
            expectedGrantRevision = 1L,
            featureEnabled = true,
            localEmergencyStopActive = false,
            hasUnrelatedArrestMeSession = false
        )
        assertTrue(applied is LeaseDecision.Applied)
        val lease = (applied as LeaseDecision.Applied).lease
        assertEquals(nowElapsed + 117_000L, lease.expiresAtElapsedMs)

        // 4. Duplicate command ID NEVER extends lease
        val (nonce4, _) = receiver.beginPoll()
        val dup = receiver.evaluateCommand(
            cmd = cmd.copy(nonce = nonce4),
            expectedPeerId = "peer-1",
            expectedEpoch = "epoch-1",
            expectedGrantRevision = 1L,
            featureEnabled = true,
            localEmergencyStopActive = false,
            hasUnrelatedArrestMeSession = false
        )
        assertEquals(LeaseDecision.Rejected("duplicate_command"), dup)

        // 5. Local emergency stop writes persistent terminal tombstone blocking late renewals
        assertEquals("sess-1", receiver.triggerLocalEmergencyStop())
        assertNull(receiver.currentValidLease())
        val (nonce5, _) = receiver.beginPoll()
        val afterStop = receiver.evaluateCommand(
            cmd = cmd.copy(commandId = "cmd-2", nonce = nonce5),
            expectedPeerId = "peer-1",
            expectedEpoch = "epoch-1",
            expectedGrantRevision = 1L,
            featureEnabled = true,
            localEmergencyStopActive = false,
            hasUnrelatedArrestMeSession = false
        )
        assertEquals(LeaseDecision.Rejected("revoked_or_stopped"), afterStop)
    }

    private class InMemoryLifeOsDao : LifeOsSyncDao {
        private val outbox = mutableListOf<LifeOsOutboxEntity>()
        private var cursor: LifeOsSourceCursorEntity? = null
        private val tombstones = mutableMapOf<String, LifeOsFocusTombstoneEntity>()

        override suspend fun peekHead() = outbox.minByOrNull { it.seq }
        override suspend fun listAll() = outbox.sortedBy { it.seq }
        override suspend fun count() = outbox.size
        override suspend fun totalBytes() = outbox.sumOf { it.byteSize.toLong() }
        override suspend fun insertOutbox(entity: LifeOsOutboxEntity) { outbox.add(entity) }
        override suspend fun deleteExactAck(seq: Long, opId: String, digest: String): Int {
            val before = outbox.size
            outbox.removeAll { it.seq == seq && it.opId == opId && it.digest == digest }
            return before - outbox.size
        }
        override suspend fun deleteExpiredBefore(cutoffUtcMs: Long): Int {
            val before = outbox.size
            outbox.removeAll { it.createdUtcMs < cutoffUtcMs }
            return before - outbox.size
        }
        override suspend fun clearOutbox() { outbox.clear() }
        override suspend fun getCursor() = cursor
        override suspend fun upsertCursor(cursor: LifeOsSourceCursorEntity) { this.cursor = cursor }
        override suspend fun clearCursor() { cursor = null }
        override suspend fun getTombstone(commandId: String) = tombstones[commandId]
        override suspend fun getTerminalSessionTombstone(sessionId: String) =
            tombstones.values.firstOrNull {
                it.sessionId == sessionId && (it.status == "manual_stop" || it.status == "revoked")
            }
        override suspend fun upsertTombstone(entity: LifeOsFocusTombstoneEntity) {
            tombstones[entity.commandId] = entity
        }
        override suspend fun pruneOldTombstones(cutoffUtcMs: Long) {
            tombstones.entries.removeAll { it.value.recordedUtcMs < cutoffUtcMs }
        }
    }
}

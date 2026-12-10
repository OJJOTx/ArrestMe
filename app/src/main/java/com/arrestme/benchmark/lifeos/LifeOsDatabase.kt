package com.arrestme.benchmark.lifeos

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Isolated Room database for LifeOS companion sync & focus lease tombstones.
 * Strictly separate from ArrestMe's core `ArrestDatabase` so existing self/partner/mutual
 * session semantics and schema migrations are completely unaffected.
 */
@Entity(
    tableName = "lifeos_outbox",
    indices = [Index(value = ["opId"], unique = true)]
)
data class LifeOsOutboxEntity(
    @PrimaryKey val seq: Long,
    val opId: String,
    val peerId: String,
    val epoch: String,
    val revision: Long,
    val kind: String,
    val bodyJson: String,
    val digest: String,
    val byteSize: Int,
    val createdUtcMs: Long
)

@Entity(tableName = "lifeos_source_cursor")
data class LifeOsSourceCursorEntity(
    @PrimaryKey val id: Int = 1,
    val peerId: String,
    val epoch: String,
    val revision: Long,
    val lastSeq: Long,
    val openGenerationId: String?,
    val openAnchorUtcMs: Long?,
    val coveredUntilOffsetMs: Long,
    val lastBatchSeq: Long,
    val lastCollectedUtcMs: Long?,
    val lastSyncedUtcMs: Long?,
    val lastLiveUtcMs: Long?,
    val outboxLossCount: Long
)

@Entity(tableName = "lifeos_focus_tombstones")
data class LifeOsFocusTombstoneEntity(
    @PrimaryKey val commandId: String,
    val sessionId: String,
    val status: String, // "applied" | "released" | "manual_stop" | "revoked" | "expired"
    val leaseExpiresElapsedMs: Long,
    val recordedUtcMs: Long
)

@Dao
interface LifeOsSyncDao {
    @Query("SELECT * FROM lifeos_outbox ORDER BY seq ASC LIMIT 1")
    suspend fun peekHead(): LifeOsOutboxEntity?

    @Query("SELECT * FROM lifeos_outbox ORDER BY seq ASC")
    suspend fun listAll(): List<LifeOsOutboxEntity>

    @Query("SELECT COUNT(*) FROM lifeos_outbox")
    suspend fun count(): Int

    @Query("SELECT COALESCE(SUM(byteSize), 0) FROM lifeos_outbox")
    suspend fun totalBytes(): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOutbox(entity: LifeOsOutboxEntity)

    @Query("DELETE FROM lifeos_outbox WHERE seq = :seq AND opId = :opId AND digest = :digest")
    suspend fun deleteExactAck(seq: Long, opId: String, digest: String): Int

    @Query("DELETE FROM lifeos_outbox WHERE createdUtcMs < :cutoffUtcMs")
    suspend fun deleteExpiredBefore(cutoffUtcMs: Long): Int

    @Query("DELETE FROM lifeos_outbox")
    suspend fun clearOutbox()

    @Query("SELECT * FROM lifeos_source_cursor WHERE id = 1")
    suspend fun getCursor(): LifeOsSourceCursorEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCursor(cursor: LifeOsSourceCursorEntity)

    @Query("DELETE FROM lifeos_source_cursor")
    suspend fun clearCursor()

    @Query("SELECT * FROM lifeos_focus_tombstones WHERE commandId = :commandId")
    suspend fun getTombstone(commandId: String): LifeOsFocusTombstoneEntity?

    @Query("SELECT * FROM lifeos_focus_tombstones WHERE sessionId = :sessionId AND status IN ('manual_stop', 'revoked') LIMIT 1")
    suspend fun getTerminalSessionTombstone(sessionId: String): LifeOsFocusTombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTombstone(entity: LifeOsFocusTombstoneEntity)

    @Query("DELETE FROM lifeos_focus_tombstones WHERE recordedUtcMs < :cutoffUtcMs")
    suspend fun pruneOldTombstones(cutoffUtcMs: Long)
}

@Database(
    entities = [
        LifeOsOutboxEntity::class,
        LifeOsSourceCursorEntity::class,
        LifeOsFocusTombstoneEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class LifeOsDatabase : RoomDatabase() {
    abstract fun syncDao(): LifeOsSyncDao

    companion object {
        @Volatile
        private var INSTANCE: LifeOsDatabase? = null

        fun getInstance(context: Context): LifeOsDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    LifeOsDatabase::class.java,
                    "lifeos_sync.db"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

/**
 * Transactional durable Room outbox store enforcing:
 * - Bounded FIFO capacity (default 2,000 ops / 32 MiB / 7-day horizon).
 * - Exact commit ACK verification `(peer, epoch, revision, seq, op_id, digest)` before prune.
 * - Explicit loss accounting on overflow/horizon expiry (never silent overwrite).
 */
class LifeOsOutboxStore(
    private val db: LifeOsDatabase,
    private val maxOps: Int = MAX_OPS,
    private val maxBytes: Long = MAX_BYTES,
    private val maxHorizonMs: Long = MAX_HORIZON_MS
) {
    private val dao = db.syncDao()

    suspend fun initializeEnrollment(
        peerId: String,
        epoch: String,
        revision: Long,
        nowUtcMs: Long
    ) = db.withTransaction {
        dao.clearOutbox()
        dao.upsertCursor(
            LifeOsSourceCursorEntity(
                id = 1,
                peerId = peerId,
                epoch = epoch,
                revision = revision,
                lastSeq = 0L,
                openGenerationId = null,
                openAnchorUtcMs = null,
                coveredUntilOffsetMs = 0L,
                lastBatchSeq = 0L,
                lastCollectedUtcMs = null,
                lastSyncedUtcMs = null,
                lastLiveUtcMs = nowUtcMs,
                outboxLossCount = 0L
            )
        )
    }

    suspend fun enqueueAtomic(
        kind: String,
        body: JsonObject,
        nowUtcMs: Long,
        collectedUntilUtcMs: Long? = null,
        updateCursor: (LifeOsSourceCursorEntity) -> LifeOsSourceCursorEntity = { it }
    ): LifeOsOutboxEntity? = db.withTransaction {
        val cursor = dao.getCursor() ?: return@withTransaction null

        // Enforce 7-day horizon before enqueue; record explicit loss if aged-out ops are pruned.
        val agedOut = dao.deleteExpiredBefore(nowUtcMs - maxHorizonMs)
        var lossCount = cursor.outboxLossCount + agedOut

        val nextSeq = cursor.lastSeq + 1
        val opId = UUID.randomUUID().toString()
        val envelope = buildJsonObject {
            put("version", JsonPrimitive(1L))
            put("peer", JsonPrimitive(cursor.peerId))
            put("epoch", JsonPrimitive(cursor.epoch))
            put("revision", JsonPrimitive(cursor.revision))
            put("seq", JsonPrimitive(nextSeq))
            put("op_id", JsonPrimitive(opId))
            put("kind", JsonPrimitive(kind))
            put("body", body)
        }
        val canonicalEnvelope = LifeOsCanonicalJson.canonicalize(envelope)
        val digest = LifeOsCanonicalJson.sha256HexString(canonicalEnvelope)
        val byteSize = canonicalEnvelope.toByteArray(Charsets.UTF_8).size

        val currentCount = dao.count()
        val currentBytes = dao.totalBytes()
        if (currentCount >= maxOps || currentBytes + byteSize > maxBytes) {
            // Bounded FIFO: retain oldest unsent data, refuse silent overwrite, mark explicit loss.
            dao.upsertCursor(cursor.copy(outboxLossCount = lossCount + 1))
            return@withTransaction null
        }

        val canonicalBody = LifeOsCanonicalJson.canonicalize(body)
        val entity = LifeOsOutboxEntity(
            seq = nextSeq,
            opId = opId,
            peerId = cursor.peerId,
            epoch = cursor.epoch,
            revision = cursor.revision,
            kind = kind,
            bodyJson = canonicalBody,
            digest = digest,
            byteSize = byteSize,
            createdUtcMs = nowUtcMs
        )
        dao.insertOutbox(entity)
        val updated = updateCursor(cursor).copy(
            lastSeq = nextSeq,
            lastCollectedUtcMs = collectedUntilUtcMs ?: cursor.lastCollectedUtcMs,
            outboxLossCount = lossCount
        )
        dao.upsertCursor(updated)
        entity
    }

    suspend fun peekHead(): LifeOsOutboxEntity? = dao.peekHead()

    suspend fun pendingCount(): Int = dao.count()

    suspend fun getCursor(): LifeOsSourceCursorEntity? = dao.getCursor()

    /**
     * Exact commit ACK match before deleting head op from Room outbox.
     */
    suspend fun acknowledgeExact(ack: JsonObject, nowUtcMs: Long): Boolean = db.withTransaction {
        val head = dao.peekHead() ?: return@withTransaction false
        val matches = matchesExactAck(head, ack)
        if (!matches) return@withTransaction false
        val deleted = dao.deleteExactAck(head.seq, head.opId, head.digest)
        if (deleted > 0) {
            dao.getCursor()?.let { c ->
                dao.upsertCursor(c.copy(lastSyncedUtcMs = nowUtcMs))
            }
            true
        } else {
            false
        }
    }

    suspend fun recordLiveConfirmation(nowUtcMs: Long) = db.withTransaction {
        dao.getCursor()?.let { c ->
            dao.upsertCursor(c.copy(lastLiveUtcMs = nowUtcMs))
        }
    }

    suspend fun wipeAllLocalData() = db.withTransaction {
        dao.clearOutbox()
        dao.clearCursor()
    }

    companion object {
        const val MAX_OPS = 2_000
        const val MAX_BYTES = 32L * 1024L * 1024L
        const val MAX_HORIZON_MS = 7L * 24L * 3600L * 1000L

        fun buildWireEnvelope(op: LifeOsOutboxEntity): JsonObject {
            val bodyEl: JsonElement = Json.parseToJsonElement(op.bodyJson)
            return buildJsonObject {
                put("version", JsonPrimitive(1L))
                put("peer", JsonPrimitive(op.peerId))
                put("epoch", JsonPrimitive(op.epoch))
                put("revision", JsonPrimitive(op.revision))
                put("seq", JsonPrimitive(op.seq))
                put("op_id", JsonPrimitive(op.opId))
                put("kind", JsonPrimitive(op.kind))
                put("body", bodyEl)
            }
        }

        fun matchesExactAck(head: LifeOsOutboxEntity, ack: JsonObject): Boolean {
            val ackPeer = ack["peer"]?.jsonPrimitive?.content ?: return false
            val ackEpoch = ack["epoch"]?.jsonPrimitive?.content ?: return false
            val ackRev = ack["revision"]?.jsonPrimitive?.longOrNull ?: return false
            val ackSeq = ack["seq"]?.jsonPrimitive?.longOrNull ?: return false
            val ackOpId = ack["op_id"]?.jsonPrimitive?.content ?: return false
            val ackDigest = ack["digest"]?.jsonPrimitive?.content ?: return false
            return ackPeer == head.peerId &&
                ackEpoch == head.epoch &&
                ackRev == head.revision &&
                ackSeq == head.seq &&
                ackOpId == head.opId &&
                ackDigest == head.digest
        }
    }
}

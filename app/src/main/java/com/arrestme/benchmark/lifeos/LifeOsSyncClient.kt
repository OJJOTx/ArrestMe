package com.arrestme.benchmark.lifeos

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class PendingEnrollmentClaim(
    val enrollUrl: String,
    val syncUrl: String,
    val logicalHostname: String,
    val caPem: String,
    val caFingerprint: String,
    val inviteId: String,
    val csrFingerprint: String,
    val pollSecret: String
)

sealed class EnrollmentPollOutcome {
    data object Pending : EnrollmentPollOutcome()
    data class Approved(
        val peerId: String,
        val epoch: String,
        val revision: Long,
        val scopes: List<String>
    ) : EnrollmentPollOutcome()
    data class Rejected(val reason: String) : EnrollmentPollOutcome()
}

data class SyncDrainSummary(
    val collectedBatches: Int,
    val uploadedOps: Int,
    val remainingPending: Int,
    val serverClockOffsetMs: Long?,
    val error: String? = null
)

/**
 * TLS 1.3 enrollment + mTLS data sync client for LifeOS Windows Agent.
 * Strictly read-only/telemetry-first (`usage:write`, `snapshot:read`).
 */
class LifeOsSyncClient(
    private val pki: LifeOsPkiManager,
    private val outbox: LifeOsOutboxStore,
    private val collector: LifeOsUsageCollector
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun claimEnrollment(
        enrollUrl: String,
        syncUrl: String,
        logicalHostname: String,
        caPem: String,
        caFingerprint: String,
        inviteId: String,
        token: String,
        scopes: List<String>,
        deviceLabel: String = "android-arrestme"
    ): Result<PendingEnrollmentClaim> = withContext(Dispatchers.IO) {
        runCatching {
            val (csrPem, csrFp) = pki.generateSignedCsrPem(deviceLabel)
            val client = pki.buildPinnedTls13Client(
                caPem = caPem,
                expectedCaFingerprint = caFingerprint,
                logicalHostname = logicalHostname,
                clientCertPem = null
            )
            val payload = buildJsonObject {
                put("invite_id", JsonPrimitive(inviteId.trim()))
                put("token", JsonPrimitive(token.trim()))
                put("csr_pem", JsonPrimitive(csrPem))
                put("scopes", JsonArray(scopes.map(::JsonPrimitive)))
            }
            val url = "${enrollUrl.trimEnd('/')}/v1/pair/claim"
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("Enrollment claim rejected (${resp.code}): $raw")
                }
                val obj = Json.parseToJsonElement(raw).jsonObject
                val returnedFp = obj["csr_fingerprint"]?.jsonPrimitive?.content
                    ?: error("missing csr_fingerprint in claim response")
                require(returnedFp == csrFp) { "CSR fingerprint mismatch from server" }
                val pollSecret = obj["poll_secret"]?.jsonPrimitive?.content
                    ?: error("missing poll_secret in claim response")
                PendingEnrollmentClaim(
                    enrollUrl = enrollUrl.trimEnd('/'),
                    syncUrl = syncUrl.trimEnd('/'),
                    logicalHostname = logicalHostname.trim(),
                    caPem = caPem,
                    caFingerprint = caFingerprint.trim(),
                    inviteId = inviteId.trim(),
                    csrFingerprint = csrFp,
                    pollSecret = pollSecret
                )
            }
        }
    }

    suspend fun pollEnrollmentStatus(claim: PendingEnrollmentClaim): Result<EnrollmentPollOutcome> =
        withContext(Dispatchers.IO) {
            runCatching {
                val client = pki.buildPinnedTls13Client(
                    caPem = claim.caPem,
                    expectedCaFingerprint = claim.caFingerprint,
                    logicalHostname = claim.logicalHostname,
                    clientCertPem = null
                )
                val payload = buildJsonObject {
                    put("invite_id", JsonPrimitive(claim.inviteId))
                    put("poll_secret", JsonPrimitive(claim.pollSecret))
                    put("csr_fingerprint", JsonPrimitive(claim.csrFingerprint))
                }
                val req = Request.Builder()
                    .url("${claim.enrollUrl}/v1/pair/status")
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        error("Enrollment status error (${resp.code}): $raw")
                    }
                    val obj = Json.parseToJsonElement(raw).jsonObject
                    when (obj["status"]?.jsonPrimitive?.content) {
                        "pending" -> EnrollmentPollOutcome.Pending
                        "approved" -> {
                            val peerId = obj["peer_id"]?.jsonPrimitive?.content
                                ?: error("missing peer_id")
                            val epoch = obj["epoch"]?.jsonPrimitive?.content
                                ?: error("missing epoch")
                            val revision = obj["revision"]?.jsonPrimitive?.longOrNull
                                ?: error("missing revision")
                            val certPem = obj["client_cert_pem"]?.jsonPrimitive?.content
                                ?: error("missing client_cert_pem")
                            val scopes = (obj["scopes"] as? JsonArray)
                                ?.map { it.jsonPrimitive.content }
                                .orEmpty()
                            val now = System.currentTimeMillis()
                            pki.saveEnrollmentResult(
                                enrollUrl = claim.enrollUrl,
                                syncUrl = claim.syncUrl,
                                logicalHostname = claim.logicalHostname,
                                caPem = claim.caPem,
                                caFingerprint = claim.caFingerprint,
                                clientCertPem = certPem,
                                peerId = peerId,
                                epoch = epoch,
                                revision = revision
                            )
                            outbox.initializeEnrollment(peerId, epoch, revision, now)
                            EnrollmentPollOutcome.Approved(peerId, epoch, revision, scopes)
                        }
                        else -> EnrollmentPollOutcome.Rejected(
                            obj["reason"]?.jsonPrimitive?.content ?: "rejected"
                        )
                    }
                }
            }
        }

    /**
     * Collects fresh UsageStats spans into the durable Room outbox, then drains
     * pending ops in strict FIFO order over mTLS TLS 1.3, deleting each head op
     * ONLY after exact commit ACK verification.
     */
    suspend fun collectAndSyncNow(): SyncDrainSummary = withContext(Dispatchers.IO) {
        val settings = pki.currentSettings()
        if (!settings.enabled || !settings.paired) {
            return@withContext SyncDrainSummary(0, 0, outbox.pendingCount(), null, "Not paired or disabled")
        }
        val collected = collector.collectIntoOutbox()
        val client = runCatching {
            pki.buildPinnedTls13Client(
                caPem = settings.pinnedCaPem,
                expectedCaFingerprint = settings.pinnedCaFingerprint,
                logicalHostname = settings.logicalHostname,
                clientCertPem = settings.clientCertPem
            )
        }.getOrElse { err ->
            return@withContext SyncDrainSummary(
                collected,
                0,
                outbox.pendingCount(),
                null,
                "TLS client init failed: ${err.message}"
            )
        }

        val base = settings.syncUrl.trimEnd('/')
        val offsetMs = runCatching {
            val t1 = System.currentTimeMillis()
            val req = Request.Builder().url("$base/v1/time").get().build()
            client.newCall(req).execute().use { resp ->
                val t4 = System.currentTimeMillis()
                if (!resp.isSuccessful) null
                else {
                    val obj = Json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    val serverMs = obj["server_utc_ms"]?.jsonPrimitive?.longOrNull
                    if (serverMs != null && (t4 - t1) <= 5_000L) {
                        outbox.recordLiveConfirmation(t4)
                        serverMs - (t1 + t4) / 2L
                    } else null
                }
            }
        }.getOrNull()

        var uploaded = 0
        var lastError: String? = null
        while (uploaded < MAX_DRAIN_PER_RUN) {
            val head = outbox.peekHead() ?: break
            val envelope = LifeOsOutboxStore.buildWireEnvelope(head)
            val req = Request.Builder()
                .url("$base/v1/sync/op")
                .post(envelope.toString().toRequestBody(jsonMediaType))
                .build()
            val outcome = runCatching {
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code}: $raw")
                    }
                    val ackObj = Json.parseToJsonElement(raw).jsonObject
                    outbox.acknowledgeExact(ackObj, System.currentTimeMillis())
                }
            }
            if (outcome.isSuccess && outcome.getOrNull() == true) {
                uploaded++
            } else {
                lastError = outcome.exceptionOrNull()?.message ?: "ACK mismatch; head retained"
                break
            }
        }
        SyncDrainSummary(
            collectedBatches = collected,
            uploadedOps = uploaded,
            remainingPending = outbox.pendingCount(),
            serverClockOffsetMs = offsetMs,
            error = lastError
        )
    }

    suspend fun fetchTodaySnapshotReadOnly(): Result<JsonObject> = withContext(Dispatchers.IO) {
        runCatching {
            val settings = pki.currentSettings()
            require(settings.enabled && settings.paired && settings.snapshotReadScope) {
                "snapshot:read not enabled"
            }
            val client = pki.buildPinnedTls13Client(
                caPem = settings.pinnedCaPem,
                expectedCaFingerprint = settings.pinnedCaFingerprint,
                logicalHostname = settings.logicalHostname,
                clientCertPem = settings.clientCertPem
            )
            val req = Request.Builder()
                .url("${settings.syncUrl.trimEnd('/')}/v1/snapshot/today")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Snapshot fetch failed (${resp.code}): $raw")
                outbox.recordLiveConfirmation(System.currentTimeMillis())
                Json.parseToJsonElement(raw).jsonObject
            }
        }
    }

    companion object {
        private const val MAX_DRAIN_PER_RUN = 128
        private const val WORK_NAME = "lifeos_periodic_readonly_sync"

        fun schedulePeriodicSync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<LifeOsSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancelPeriodicSync(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        }
    }
}

class LifeOsSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val db = LifeOsDatabase.getInstance(applicationContext)
        val outbox = LifeOsOutboxStore(db)
        val pki = LifeOsPkiManager(applicationContext)
        val settings = pki.currentSettings()
        if (!settings.enabled || !settings.paired) {
            return Result.success()
        }
        val collector = LifeOsUsageCollector(applicationContext, outbox, pki)
        val client = LifeOsSyncClient(pki, outbox, collector)
        client.collectAndSyncNow()
        return Result.success()
    }
}

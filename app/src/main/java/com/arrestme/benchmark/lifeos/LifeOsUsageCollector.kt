package com.arrestme.benchmark.lifeos

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.UUID

/**
 * Best-effort, owner-granted Android UsageStats collector for LifeOS.
 *
 * Honesty & privacy guarantees:
 * - Never scrapes accessibility text, notification content, or private UI state.
 * - Checks AppOps `OPSTR_GET_USAGE_STATS` and user-unlocked state; records explicit
 *   `unavailable`/`permission` or `unknown`/`missing` gaps rather than fabricating spans.
 * - Filters owner-excluded packages BEFORE enqueueing into the Room outbox (`redacted`/`privacy`).
 * - Deduplicates overlapping / same-millisecond UsageEvents transitions conservatively.
 * - Emits contiguous half-open `[start, end)` spans matching LifeOS `crates/lifeos-sync` protocol.
 */
class LifeOsUsageCollector(
    private val context: Context,
    private val outbox: LifeOsOutboxStore,
    private val pki: LifeOsPkiManager
) {
    private val appContext = context.applicationContext

    data class SanitizedSpan(
        val startOffsetMs: Long,
        val endOffsetMs: Long,
        val coverage: String, // "observed" | "redacted" | "unknown" | "unavailable"
        val subject: String?, // "pkg:<package>" when observed, null otherwise
        val reason: String?   // null when observed, allowed gap reason otherwise
    )

    fun hasUsageStatsPermission(): Boolean {
        val appOps = appContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                appContext.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                appContext.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun isUserUnlocked(): Boolean {
        val um = appContext.getSystemService(Context.USER_SERVICE) as? UserManager
        return um?.isUserUnlocked ?: true
    }

    fun isKeyguardLocked(): Boolean {
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isKeyguardLocked ?: false
    }

    /**
     * Collects new usage transitions since the last persisted cursor and enqueues
     * contiguous `open` / `batch` operations atomically into Room.
     */
    suspend fun collectIntoOutbox(nowUtcMs: Long = System.currentTimeMillis()): Int {
        val settings = pki.currentSettings()
        if (!settings.enabled || !settings.paired || !settings.usageWriteScope) return 0

        val cursor = outbox.getCursor() ?: return 0
        val bootKey = "android-boot-${(nowUtcMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L) / 10_000L}"
        val sessionKey = "user-${Process.myUserHandle().hashCode()}"

        var openGenId = cursor.openGenerationId
        var anchorUtc = cursor.openAnchorUtcMs
        var coveredUntil = cursor.coveredUntilOffsetMs
        var batchSeq = cursor.lastBatchSeq

        // Ensure an open generation exists
        if (openGenId == null || anchorUtc == null) {
            val newGenId = UUID.randomUUID().toString()
            val newAnchor = (nowUtcMs - DEFAULT_INITIAL_LOOKBACK_MS).coerceAtLeast(0L)
            val openBody = buildJsonObject {
                put("generation_id", JsonPrimitive(newGenId))
                put("anchor_utc_ms", JsonPrimitive(newAnchor))
                put("clock_basis", JsonPrimitive("reported_utc"))
                put("boot_key", JsonPrimitive(bootKey))
                put("session_key", JsonPrimitive(sessionKey))
            }
            val enq = outbox.enqueueAtomic("open", openBody, nowUtcMs) { c ->
                c.copy(
                    openGenerationId = newGenId,
                    openAnchorUtcMs = newAnchor,
                    coveredUntilOffsetMs = 0L,
                    lastBatchSeq = 0L
                )
            } ?: return 0
            openGenId = newGenId
            anchorUtc = newAnchor
            coveredUntil = 0L
            batchSeq = 0L
            if (enq.seq <= 0L) return 0
        }

        val windowStartUtc = anchorUtc + coveredUntil
        val windowEndUtc = nowUtcMs
        if (windowEndUtc <= windowStartUtc + MIN_WINDOW_MS) return 0

        val spans: List<SanitizedSpan> = when {
            !hasUsageStatsPermission() -> listOf(
                SanitizedSpan(
                    startOffsetMs = coveredUntil,
                    endOffsetMs = windowEndUtc - anchorUtc,
                    coverage = "unavailable",
                    subject = null,
                    reason = "permission"
                )
            )
            !isUserUnlocked() -> listOf(
                SanitizedSpan(
                    startOffsetMs = coveredUntil,
                    endOffsetMs = windowEndUtc - anchorUtc,
                    coverage = "unknown",
                    subject = null,
                    reason = "missing"
                )
            )
            else -> queryUsageSpans(
                anchorUtcMs = anchorUtc,
                startOffsetMs = coveredUntil,
                endOffsetMs = windowEndUtc - anchorUtc,
                excludedPackages = settings.excludedPackages
            )
        }

        if (spans.isEmpty()) return 0

        var enqueued = 0
        for (chunk in spans.chunked(MAX_SPANS_PER_BATCH)) {
            val nextBatchSeq = batchSeq + 1
            val batchId = UUID.randomUUID().toString()
            val endOffset = chunk.last().endOffsetMs
            val batchBody = buildJsonObject {
                put("generation_id", JsonPrimitive(openGenId))
                put("sequence", JsonPrimitive(nextBatchSeq))
                put("batch_id", JsonPrimitive(batchId))
                put(
                    "spans",
                    JsonArray(
                        chunk.map { sp ->
                            buildJsonObject {
                                put("start", JsonPrimitive(sp.startOffsetMs))
                                put("end", JsonPrimitive(sp.endOffsetMs))
                                put("coverage", JsonPrimitive(sp.coverage))
                                put("subject", sp.subject?.let(::JsonPrimitive) ?: JsonNull)
                                put("reason", sp.reason?.let(::JsonPrimitive) ?: JsonNull)
                            }
                        }
                    )
                )
            }
            val res = outbox.enqueueAtomic(
                kind = "batch",
                body = batchBody,
                nowUtcMs = nowUtcMs,
                collectedUntilUtcMs = anchorUtc + endOffset
            ) { c ->
                c.copy(coveredUntilOffsetMs = endOffset, lastBatchSeq = nextBatchSeq)
            } ?: break
            if (res.seq > 0L) {
                batchSeq = nextBatchSeq
                coveredUntil = endOffset
                enqueued++
            }
        }
        return enqueued
    }

    private fun queryUsageSpans(
        anchorUtcMs: Long,
        startOffsetMs: Long,
        endOffsetMs: Long,
        excludedPackages: Set<String>
    ): List<SanitizedSpan> {
        val usm = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return listOf(
                SanitizedSpan(startOffsetMs, endOffsetMs, "unavailable", null, "missing")
            )

        val queryStart = (anchorUtcMs + startOffsetMs - OVERLAP_LOOKBACK_MS).coerceAtLeast(0L)
        val queryEnd = anchorUtcMs + endOffsetMs
        val events = runCatching { usm.queryEvents(queryStart, queryEnd) }.getOrNull()
            ?: return listOf(
                SanitizedSpan(startOffsetMs, endOffsetMs, "unknown", null, "retention")
            )

        // Collect sorted transitions with same-ms deduplication
        data class Transition(val tsUtcMs: Long, val pkg: String?, val screenOff: Boolean)
        val transitions = mutableListOf<Transition>()
        val ev = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val ts = ev.timeStamp
            if (ts < queryStart || ts > queryEnd) continue
            when (ev.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    val pkg = sanitizePackageName(ev.packageName)
                    if (pkg != null) transitions.add(Transition(ts, pkg, false))
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.KEYGUARD_SHOWN -> {
                    transitions.add(Transition(ts, null, true))
                }
            }
        }

        if (transitions.isEmpty()) {
            return listOf(
                SanitizedSpan(
                    startOffsetMs = startOffsetMs,
                    endOffsetMs = endOffsetMs,
                    coverage = "unknown",
                    subject = null,
                    reason = "missing"
                )
            )
        }

        // Deduplicate same-millisecond transitions by retaining last transition at identical timestamp
        val deduped = linkedMapOf<Long, Transition>()
        for (t in transitions.sortedBy { it.tsUtcMs }) {
            deduped[t.tsUtcMs] = t
        }

        var activePkg: String? = null
        for (t in deduped.values) {
            if (t.tsUtcMs <= anchorUtcMs + startOffsetMs) {
                activePkg = if (t.screenOff) null else t.pkg
            }
        }

        val out = mutableListOf<SanitizedSpan>()
        var cursorOffset = startOffsetMs

        fun emitSegment(segEnd: Long, pkg: String?) {
            if (segEnd <= cursorOffset) return
            val span = when {
                pkg == null -> SanitizedSpan(cursorOffset, segEnd, "unknown", null, "missing")
                excludedPackages.contains(pkg) -> SanitizedSpan(cursorOffset, segEnd, "redacted", null, "privacy")
                else -> SanitizedSpan(cursorOffset, segEnd, "observed", "pkg:$pkg", null)
            }
            // Merge adjacent identical coverage/subject/reason spans
            val prev = out.lastOrNull()
            if (prev != null &&
                prev.endOffsetMs == span.startOffsetMs &&
                prev.coverage == span.coverage &&
                prev.subject == span.subject &&
                prev.reason == span.reason
            ) {
                out[out.lastIndex] = prev.copy(endOffsetMs = span.endOffsetMs)
            } else {
                out.add(span)
            }
            cursorOffset = segEnd
        }

        for (t in deduped.values) {
            val offset = (t.tsUtcMs - anchorUtcMs).coerceIn(startOffsetMs, endOffsetMs)
            if (offset > cursorOffset) {
                emitSegment(offset, activePkg)
            }
            activePkg = if (t.screenOff) null else t.pkg
        }
        if (cursorOffset < endOffsetMs) {
            emitSegment(endOffsetMs, if (isKeyguardLocked()) null else activePkg)
        }

        return out
    }

    companion object {
        private const val DEFAULT_INITIAL_LOOKBACK_MS = 5 * 60_000L
        private const val OVERLAP_LOOKBACK_MS = 60_000L
        private const val MIN_WINDOW_MS = 1_000L
        private const val MAX_SPANS_PER_BATCH = 256

        fun sanitizePackageName(raw: String?): String? {
            if (raw.isNullOrBlank() || raw.length > 250) return null
            return if (raw.all { it.isLetterOrDigit() || it == '.' || it == '_' }) raw else null
        }
    }
}

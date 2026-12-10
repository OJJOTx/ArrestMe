package com.arrestme.benchmark.lifeos

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arrestme.benchmark.ui.navigation.formatWallClockTime
import kotlinx.coroutines.launch

/**
 * Opt-in LifeOS Companion pairing & read-only telemetry screen.
 * Strictly isolated from ArrestMe self/partner/mutual sessions and cloud backend.
 * Remote focus control remains disabled by default until physical Redmi Note 10S safety gate passes.
 */
@Composable
fun LifeOsSettingsScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { LifeOsDatabase.getInstance(context) }
    val outbox = remember { LifeOsOutboxStore(db) }
    val pki = remember { LifeOsPkiManager(context) }
    val collector = remember { LifeOsUsageCollector(context, outbox, pki) }
    val syncClient = remember { LifeOsSyncClient(pki, outbox, collector) }
    val leaseReceiver = remember { LifeOsLeaseReceiver(db.syncDao()) }

    val settings by pki.settingsFlow.collectAsState(initial = LifeOsSettingsState())
    var cursor by remember { mutableStateOf<LifeOsSourceCursorEntity?>(null) }
    var pendingOps by remember { mutableIntStateOf(0) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    var enrollUrl by remember { mutableStateOf("https://192.168.1.10:8444") }
    var syncUrl by remember { mutableStateOf("https://192.168.1.10:8443") }
    var logicalHostname by remember { mutableStateOf("lifeos.local") }
    var caPem by remember { mutableStateOf("") }
    var caFingerprint by remember { mutableStateOf("") }
    var inviteId by remember { mutableStateOf("") }
    var inviteToken by remember { mutableStateOf("") }
    var pendingClaim by remember { mutableStateOf<PendingEnrollmentClaim?>(null) }

    suspend fun refreshStats() {
        cursor = outbox.getCursor()
        pendingOps = outbox.pendingCount()
    }

    LaunchedEffect(settings.paired, settings.enabled) {
        refreshStats()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "LifeOS Local Companion",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            OutlinedButton(onClick = onBack) { Text("Back") }
        }

        Text(
            text = "Optional LAN-only mTLS TLS 1.3 telemetry bridge to your Windows LifeOS agent. ArrestMe self/partner/mutual sessions remain 100% independent. Remote phone focus control is OFF by default.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Enable LifeOS Companion", fontWeight = FontWeight.SemiBold)
                    Switch(
                        checked = settings.enabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                pki.setEnabled(enabled)
                                if (enabled && settings.paired) {
                                    LifeOsSyncClient.schedulePeriodicSync(context)
                                } else {
                                    LifeOsSyncClient.cancelPeriodicSync(context)
                                }
                            }
                        }
                    )
                }

                Text("Paired: ${if (settings.paired) "Yes (${settings.peerId.take(8)}...)" else "No"}")
                Text("UsageStats Permission: ${if (collector.hasUsageStatsPermission()) "Granted" else "Missing (explicit gap recorded)"}")
                Text("Pending Outbox Ops: $pendingOps (Loss count: ${cursor?.outboxLossCount ?: 0})")
                Text("Last Collected: ${formatWallClockTime(cursor?.lastCollectedUtcMs ?: 0L)}")
                Text("Last Synced (mTLS ACK): ${formatWallClockTime(cursor?.lastSyncedUtcMs ?: 0L)}")
                Text("Last Live Confirmation: ${formatWallClockTime(cursor?.lastLiveUtcMs ?: 0L)}")
                Text(
                    text = "Remote Focus Control: DISABLED (awaiting Redmi Note 10S native safety gate)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }

        if (statusMessage != null) {
            Text(
                text = statusMessage!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        // Scope consents
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Telemetry Scopes (Opt-In)", fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("usage:write (Sanitized app durations)")
                    Switch(
                        checked = settings.usageWriteScope,
                        onCheckedChange = { checked ->
                            scope.launch { pki.setScopes(checked, settings.snapshotReadScope) }
                        }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("snapshot:read (Read-only Today summary)")
                    Switch(
                        checked = settings.snapshotReadScope,
                        onCheckedChange = { checked ->
                            scope.launch { pki.setScopes(settings.usageWriteScope, checked) }
                        }
                    )
                }
            }
        }

        if (!settings.paired) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Pair with Windows LifeOS (TLS 1.3 CSR)", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = enrollUrl,
                        onValueChange = { enrollUrl = it },
                        label = { Text("Enrollment TLS URL (e.g. https://192.168.x.x:8444)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = syncUrl,
                        onValueChange = { syncUrl = it },
                        label = { Text("mTLS Data URL (e.g. https://192.168.x.x:8443)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = logicalHostname,
                        onValueChange = { logicalHostname = it },
                        label = { Text("Pinned Logical Hostname") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = caFingerprint,
                        onValueChange = { caFingerprint = it },
                        label = { Text("Pinned Root CA SHA-256 Fingerprint") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = caPem,
                        onValueChange = { caPem = it },
                        label = { Text("LifeOS Local CA PEM (ca.pem)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = inviteId,
                        onValueChange = { inviteId = it },
                        label = { Text("One-Time Invite ID") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = inviteToken,
                        onValueChange = { inviteToken = it },
                        label = { Text("One-Time Invite Secret Token") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            scope.launch {
                                val requested = buildList {
                                    if (settings.usageWriteScope) add("usage:write")
                                    if (settings.snapshotReadScope) add("snapshot:read")
                                }
                                syncClient.claimEnrollment(
                                    enrollUrl = enrollUrl,
                                    syncUrl = syncUrl,
                                    logicalHostname = logicalHostname,
                                    caPem = caPem,
                                    caFingerprint = caFingerprint,
                                    inviteId = inviteId,
                                    token = inviteToken,
                                    scopes = requested
                                ).onSuccess { claim ->
                                    pendingClaim = claim
                                    statusMessage = "CSR submitted! Approve on Windows CLI with CSR fingerprint: ${claim.csrFingerprint}"
                                }.onFailure { err ->
                                    statusMessage = "Claim failed: ${err.message}"
                                }
                            }
                        }) {
                            Text("1. Submit CSR")
                        }

                        if (pendingClaim != null) {
                            OutlinedButton(onClick = {
                                val claim = pendingClaim ?: return@OutlinedButton
                                scope.launch {
                                    syncClient.pollEnrollmentStatus(claim)
                                        .onSuccess { outcome ->
                                            when (outcome) {
                                                EnrollmentPollOutcome.Pending ->
                                                    statusMessage = "Waiting for owner approval on Windows..."
                                                is EnrollmentPollOutcome.Approved -> {
                                                    pendingClaim = null
                                                    LifeOsSyncClient.schedulePeriodicSync(context)
                                                    refreshStats()
                                                    statusMessage = "Paired! Peer ${outcome.peerId.take(8)}... scopes=${outcome.scopes}"
                                                }
                                                is EnrollmentPollOutcome.Rejected ->
                                                    statusMessage = "Enrollment rejected: ${outcome.reason}"
                                            }
                                        }
                                        .onFailure { err ->
                                            statusMessage = "Status check failed: ${err.message}"
                                        }
                                }
                            }) {
                                Text("2. Complete Pairing")
                            }
                        }
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        scope.launch {
                            val summary = syncClient.collectAndSyncNow()
                            refreshStats()
                            statusMessage = "Collected ${summary.collectedBatches}, uploaded ${summary.uploadedOps}, pending ${summary.remainingPending}" +
                                (summary.error?.let { " (error: $it)" } ?: "")
                        }
                    }
                ) {
                    Text("Sync Now")
                }

                OutlinedButton(
                    onClick = {
                        scope.launch {
                            LifeOsSyncClient.cancelPeriodicSync(context)
                            pki.clearPairing()
                            outbox.wipeAllLocalData()
                            refreshStats()
                            statusMessage = "Unpaired and local LifeOS outbox wiped."
                        }
                    }
                ) {
                    Text("Unpair & Clear")
                }
            }
        }

        HorizontalDivider()

        Button(
            onClick = {
                scope.launch {
                    pki.setLocalEmergencyStop(true)
                    val stopped = leaseReceiver.triggerLocalEmergencyStop()
                    statusMessage = "Local Emergency Stop active" + (stopped?.let { " (stopped LifeOS lease $it)" } ?: "")
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Immediate Local Stop & Revoke LifeOS Control")
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

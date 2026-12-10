package com.arrestme.benchmark.lifeos

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

val Context.lifeOsDataStore: DataStore<Preferences> by preferencesDataStore(name = "lifeos_companion_prefs")

data class LifeOsSettingsState(
    val enabled: Boolean = false,
    val paired: Boolean = false,
    val enrollUrl: String = "",
    val syncUrl: String = "",
    val logicalHostname: String = "lifeos.local",
    val pinnedCaPem: String = "",
    val pinnedCaFingerprint: String = "",
    val clientCertPem: String = "",
    val peerId: String = "",
    val epoch: String = "",
    val revision: Long = 0L,
    val usageWriteScope: Boolean = true,
    val snapshotReadScope: Boolean = true,
    /** Remote focus control MUST remain OFF by default until physical Redmi Note 10S safety gate passes. */
    val focusControlEnabled: Boolean = false,
    val excludedPackages: Set<String> = emptySet(),
    val localEmergencyStopActive: Boolean = false
)

/**
 * Manages non-exportable Android Keystore ECDSA P-256 identity, PKCS#10 CSR creation,
 * pinned LifeOS local CA verification, logical hostname verification, and TLS 1.3-only OkHttp clients.
 *
 * Security invariants:
 * - Never installs any CA into the Android system trust store.
 * - Never uses trust-all TrustManager or blind HostnameVerifier.
 * - Private key remains non-exportable inside AndroidKeyStore.
 * - TLS 1.3 only (`TlsVersion.TLS_1_3`), short timeouts, no early data.
 */
class LifeOsPkiManager(private val context: Context) {

    private val dataStore = context.applicationContext.lifeOsDataStore

    val settingsFlow: Flow<LifeOsSettingsState> = dataStore.data.map { prefs ->
        LifeOsSettingsState(
            enabled = prefs[KEY_ENABLED] ?: false,
            paired = prefs[KEY_PAIRED] ?: false,
            enrollUrl = prefs[KEY_ENROLL_URL] ?: "",
            syncUrl = prefs[KEY_SYNC_URL] ?: "",
            logicalHostname = prefs[KEY_HOSTNAME] ?: "lifeos.local",
            pinnedCaPem = prefs[KEY_CA_PEM] ?: "",
            pinnedCaFingerprint = prefs[KEY_CA_FP] ?: "",
            clientCertPem = prefs[KEY_CLIENT_CERT_PEM] ?: "",
            peerId = prefs[KEY_PEER_ID] ?: "",
            epoch = prefs[KEY_EPOCH] ?: "",
            revision = prefs[KEY_REVISION] ?: 0L,
            usageWriteScope = prefs[KEY_SCOPE_USAGE] ?: true,
            snapshotReadScope = prefs[KEY_SCOPE_SNAPSHOT] ?: true,
            focusControlEnabled = prefs[KEY_FOCUS_ENABLED] ?: false,
            excludedPackages = prefs[KEY_EXCLUDED_PKGS] ?: emptySet(),
            localEmergencyStopActive = prefs[KEY_EMERGENCY_STOP] ?: false
        )
    }

    suspend fun currentSettings(): LifeOsSettingsState = settingsFlow.first()

    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_ENABLED] = enabled }
    }

    suspend fun setScopes(usageWrite: Boolean, snapshotRead: Boolean) {
        dataStore.edit {
            it[KEY_SCOPE_USAGE] = usageWrite
            it[KEY_SCOPE_SNAPSHOT] = snapshotRead
        }
    }

    suspend fun setExcludedPackages(packages: Set<String>) {
        dataStore.edit { it[KEY_EXCLUDED_PKGS] = packages }
    }

    suspend fun setLocalEmergencyStop(active: Boolean) {
        dataStore.edit {
            it[KEY_EMERGENCY_STOP] = active
            if (active) {
                it[KEY_FOCUS_ENABLED] = false
            }
        }
    }

    suspend fun saveEnrollmentResult(
        enrollUrl: String,
        syncUrl: String,
        logicalHostname: String,
        caPem: String,
        caFingerprint: String,
        clientCertPem: String,
        peerId: String,
        epoch: String,
        revision: Long
    ) {
        dataStore.edit {
            it[KEY_ENABLED] = true
            it[KEY_PAIRED] = true
            it[KEY_ENROLL_URL] = enrollUrl
            it[KEY_SYNC_URL] = syncUrl
            it[KEY_HOSTNAME] = logicalHostname
            it[KEY_CA_PEM] = caPem
            it[KEY_CA_FP] = caFingerprint
            it[KEY_CLIENT_CERT_PEM] = clientCertPem
            it[KEY_PEER_ID] = peerId
            it[KEY_EPOCH] = epoch
            it[KEY_REVISION] = revision
            it[KEY_FOCUS_ENABLED] = false
        }
    }

    suspend fun clearPairing() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        }
        dataStore.edit {
            it[KEY_PAIRED] = false
            it[KEY_CLIENT_CERT_PEM] = ""
            it[KEY_PEER_ID] = ""
            it[KEY_EPOCH] = ""
            it[KEY_REVISION] = 0L
            it[KEY_FOCUS_ENABLED] = false
        }
    }

    /**
     * Generates or loads the non-exportable ECDSA P-256 keypair inside AndroidKeyStore
     * and signs a valid DER-encoded PKCS#10 CSR proving possession of the private key.
     */
    fun generateSignedCsrPem(commonName: String): Pair<String, String> {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(KEY_ALIAS)) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }
        val entry = ks.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
        val pubEncoded = entry.certificate.publicKey.encoded
        val csrInfo = buildCertificationRequestInfo(commonName, pubEncoded)

        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(entry.privateKey)
        sig.update(csrInfo)
        val sigBytes = sig.sign()

        val csrDer = derSequence(
            csrInfo,
            derSequence(derOid(OID_ECDSA_WITH_SHA256)),
            derBitString(sigBytes)
        )
        val fp = sha256Hex(csrDer)
        val b64 = Base64.encodeToString(csrDer, Base64.NO_WRAP)
        val wrapped = b64.chunked(64).joinToString("\n")
        val pem = "-----BEGIN CERTIFICATE REQUEST-----\n$wrapped\n-----END CERTIFICATE REQUEST-----\n"
        return pem to fp
    }

    /**
     * Builds a strict TLS 1.3-only OkHttpClient pinned to the owner's LifeOS root CA
     * and verifying the expected logical hostname (`lifeos.local`) independently of LAN IP.
     */
    fun buildPinnedTls13Client(
        caPem: String,
        expectedCaFingerprint: String,
        logicalHostname: String,
        clientCertPem: String? = null
    ): OkHttpClient {
        val caCert = parseX509Pem(caPem)
        val actualCaFp = sha256Hex(caCert.encoded)
        require(actualCaFp.equals(expectedCaFingerprint.trim(), ignoreCase = true)) {
            "LifeOS CA fingerprint mismatch: expected $expectedCaFingerprint, got $actualCaFp"
        }

        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("lifeos-ca", caCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()

        val keyManagers = if (!clientCertPem.isNullOrBlank()) {
            val clientCert = parseX509Pem(clientCertPem)
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val privateKey = (ks.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry)?.privateKey
                ?: error("AndroidKeyStore private key missing for LifeOS mTLS client")
            arrayOf(SingleClientCertKeyManager(KEY_ALIAS, arrayOf(clientCert, caCert), privateKey))
        } else {
            null
        }

        val sslContext = SSLContext.getInstance("TLSv1.3").apply {
            init(keyManagers, arrayOf(trustManager), SecureRandom())
        }
        val socketFactory: SSLSocketFactory = sslContext.socketFactory

        val tls13Only = ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
            .tlsVersions(TlsVersion.TLS_1_3)
            .build()

        // Verify that the server certificate matches the pinned logical hostname (SAN DNS/CN)
        val hostnameVerifier = HostnameVerifier { _, session ->
            val peerCert = session.peerCertificates.firstOrNull() as? X509Certificate
                ?: return@HostnameVerifier false
            val dnsSans = runCatching {
                peerCert.subjectAlternativeNames
                    ?.filter { it.size >= 2 && it[0] == 2 }
                    ?.mapNotNull { it[1] as? String }
                    .orEmpty()
            }.getOrDefault(emptyList())
            dnsSans.any { it.equals(logicalHostname, ignoreCase = true) }
        }

        return OkHttpClient.Builder()
            .connectionSpecs(listOf(tls13Only))
            .sslSocketFactory(socketFactory, trustManager)
            .hostnameVerifier(hostnameVerifier)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private fun parseX509Pem(pem: String): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8))) as X509Certificate
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun buildCertificationRequestInfo(commonName: String, spkiDer: ByteArray): ByteArray {
        val version = byteArrayOf(0x02, 0x01, 0x00) // INTEGER 0
        val cnAttr = derSequence(derOid(OID_COMMON_NAME), derUtf8String(commonName))
        val subject = derSequence(derSet(cnAttr))
        val attributes = byteArrayOf(0xA0.toByte(), 0x00) // [0] IMPLICIT empty attributes
        return derSequence(version, subject, spkiDer, attributes)
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray = derTag(0x30, concat(*parts))
    private fun derSet(vararg parts: ByteArray): ByteArray = derTag(0x31, concat(*parts))
    private fun derUtf8String(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))
    private fun derBitString(bytes: ByteArray): ByteArray = derTag(0x03, byteArrayOf(0x00) + bytes)
    private fun derOid(encoded: ByteArray): ByteArray = derTag(0x06, encoded)

    private fun derTag(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = body.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            else -> {
                out.write(0x82)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(body)
        return out.toByteArray()
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (c in chunks) out.write(c)
        return out.toByteArray()
    }

    private class SingleClientCertKeyManager(
        private val alias: String,
        private val chain: Array<X509Certificate>,
        private val privateKey: PrivateKey
    ) : X509KeyManager {
        override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String> =
            arrayOf(alias)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?): String =
            alias
        override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<X509Certificate> = chain
        override fun getPrivateKey(alias: String?): PrivateKey = privateKey
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "lifeos_mtls_client_ec_p256"

        // 2.5.4.3 (id-at-commonName)
        private val OID_COMMON_NAME = byteArrayOf(0x55, 0x04, 0x03)
        // 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
        private val OID_ECDSA_WITH_SHA256 = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)

        private val KEY_ENABLED = booleanPreferencesKey("lifeos_enabled")
        private val KEY_PAIRED = booleanPreferencesKey("lifeos_paired")
        private val KEY_ENROLL_URL = stringPreferencesKey("lifeos_enroll_url")
        private val KEY_SYNC_URL = stringPreferencesKey("lifeos_sync_url")
        private val KEY_HOSTNAME = stringPreferencesKey("lifeos_hostname")
        private val KEY_CA_PEM = stringPreferencesKey("lifeos_ca_pem")
        private val KEY_CA_FP = stringPreferencesKey("lifeos_ca_fp")
        private val KEY_CLIENT_CERT_PEM = stringPreferencesKey("lifeos_client_cert_pem")
        private val KEY_PEER_ID = stringPreferencesKey("lifeos_peer_id")
        private val KEY_EPOCH = stringPreferencesKey("lifeos_epoch")
        private val KEY_REVISION = longPreferencesKey("lifeos_revision")
        private val KEY_SCOPE_USAGE = booleanPreferencesKey("lifeos_scope_usage")
        private val KEY_SCOPE_SNAPSHOT = booleanPreferencesKey("lifeos_scope_snapshot")
        private val KEY_FOCUS_ENABLED = booleanPreferencesKey("lifeos_focus_enabled")
        private val KEY_EXCLUDED_PKGS = stringSetPreferencesKey("lifeos_excluded_pkgs")
        private val KEY_EMERGENCY_STOP = booleanPreferencesKey("lifeos_emergency_stop")
    }
}

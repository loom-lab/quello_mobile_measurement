package edu.msu.quello.mm

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Trusts exactly the server key(s) whose SPKI SHA-256 we were provisioned with.
 * This replaces CA + hostname validation (the server is a bare IP with a
 * self-signed cert): a MITM would need the server's private key. Certificate
 * expiry is deliberately not enforced so an expired cert can't strand the fleet;
 * rotate keys by provisioning a second pin first.
 */
@SuppressLint("CustomX509TrustManager")
class PinnedTrustManager(pins: Collection<String>) : X509TrustManager {
    private val pins = pins.map { it.trim().removePrefix("sha256/") }.filter { it.isNotEmpty() }.toSet()

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("empty chain")
        val pin = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded), Base64.NO_WRAP)
        if (pin !in pins) throw CertificateException("server key pin mismatch: $pin")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("client certs not supported")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

class Uploader(private val prefs: Prefs, private val store: RecordStore, private val configRepo: ConfigRepo) {

    enum class Result { DONE, RETRY, FATAL }

    private fun client(): OkHttpClient {
        val tm = PinnedTrustManager(prefs.pins.split(","))
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true } // identity is proven by the key pin above
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.MINUTES)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun base() = "https://${prefs.serverIp}:${prefs.ingestPort}"

    private fun Request.Builder.auth() = header("Authorization", "Bearer ${prefs.token}")
        .header("X-Device-Id", prefs.deviceId)

    /**
     * Upload every sealed batch, oldest first. Each batch is small (rotate_kb)
     * and idempotent (server dedupes on batch ID), so a dropped connection just
     * means that batch is re-sent next time — no resumable protocol needed.
     */
    suspend fun uploadAll(maxBatches: Int = 50): Result = withContext(Dispatchers.IO) {
        val http = client()
        var n = 0
        for (f in store.pending()) {
            if (n++ >= maxBatches) break
            val body = f.readBytes()
            val sha = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
            val req = Request.Builder().url("${base()}/v1/upload").auth()
                .header("X-Batch-Id", f.name.removeSuffix(".jsonl.gz"))
                .header("X-Content-SHA256", sha)
                .post(body.toRequestBody("application/gzip".toMediaType()))
                .build()
            try {
                http.newCall(req).execute().use { resp ->
                    val status = runCatching { JSONObject(resp.body?.string() ?: "{}").optString("status") }.getOrDefault("")
                    when {
                        resp.code == 200 -> store.markSent(f)
                        resp.code == 401 -> { prefs.lastError = "upload unauthorized (token?)"; return@withContext Result.FATAL }
                        resp.code in 400..499 && status == "rejected" -> {
                            Log.w(TAG, "server rejected ${f.name}"); store.markRejected(f)
                        }
                        else -> { prefs.lastError = "upload HTTP ${resp.code} $status"; return@withContext Result.RETRY }
                    }
                }
            } catch (e: IOException) {
                prefs.lastError = "upload: ${e.javaClass.simpleName}: ${e.message}"
                return@withContext Result.RETRY
            }
        }
        Result.DONE
    }

    /** Fetch remote config (ETag-cached). Returns true if config changed. */
    suspend fun fetchConfig(): Boolean = withContext(Dispatchers.IO) {
        val b = Request.Builder().url("${base()}/v1/config").auth()
        prefs.lastConfigEtag?.let { b.header("If-None-Match", it) }
        client().newCall(b.build()).execute().use { resp ->
            when (resp.code) {
                304 -> false
                200 -> {
                    val changed = configRepo.update(resp.body?.string() ?: throw IOException("empty config"))
                    prefs.lastConfigEtag = resp.header("ETag")
                    changed
                }
                else -> throw IOException("config HTTP ${resp.code}")
            }
        }
    }

    companion object {
        private const val TAG = "Uploader"

        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Ask WorkManager to upload soon (deduplicated; retries with backoff on flaky links). */
        fun enqueue(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("upload", ExistingWorkPolicy.KEEP, req)
        }

        /** Safety net in case alarms are delayed: try at least hourly. */
        fun schedulePeriodic(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<UploadWorker>(1, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("upload-periodic", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}

class UploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val g = Graph.get(applicationContext)
        if (!g.prefs.provisioned) return Result.success()
        // Never upload while a measurement is running: it would contaminate the test.
        return Locks.net.withLock {
            g.store.seal()
            val now = System.currentTimeMillis()
            val cfg = g.config.get()
            if (now - g.prefs.lastRun("config") > cfg.configRefreshMin * 60_000) {
                runCatching {
                    if (g.uploader.fetchConfig()) g.events.record("config_updated", JSONObject().put("version", g.config.get().version))
                    g.prefs.setLastRun("config", now)
                }.onFailure { g.prefs.lastError = "config: ${it.message}" }
            }
            val r = g.uploader.uploadAll()
            g.store.prune(cfg.keepSentDays)
            if (r == Uploader.Result.DONE) g.prefs.setLastRun("upload", now)
            when (r) {
                Uploader.Result.DONE -> Result.success()
                Uploader.Result.RETRY -> Result.retry()
                Uploader.Result.FATAL -> Result.failure()
            }
        }
    }
}

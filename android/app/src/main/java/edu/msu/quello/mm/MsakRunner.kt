package edu.msu.quello.mm

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs the bundled qmsak binary (probe/ in this repo, built for android/arm64
 * and packaged as lib/arm64-v8a/libqmsak.so so Android lets us exec it).
 *
 * The binary opens ordinary sockets, so tests use the phone's *default*
 * network. NetInfo.matchPath() checks that the default network is the path we
 * intend to measure before each run.
 */
class MsakRunner(private val ctx: Context) {
    private val bin = File(ctx.applicationInfo.nativeLibraryDir, "libqmsak.so")

    fun available() = bin.exists()

    data class Outcome(val json: JSONObject?, val error: String?, val exitCode: Int?, val wallMs: Long)

    suspend fun run(args: List<String>, timeoutMs: Long): Outcome = coroutineScope {
        if (!available()) return@coroutineScope Outcome(null, "qmsak binary missing from APK", null, 0)
        val errFile = File(ctx.cacheDir, "qmsak.stderr")
        val t0 = System.currentTimeMillis()
        val p = ProcessBuilder(listOf(bin.path) + args)
            .redirectError(errFile)
            .start()
        val stdout = async(Dispatchers.IO) { p.inputStream.bufferedReader().use { it.readText() } }
        val finished = runInterruptible(Dispatchers.IO) { p.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }
        if (!finished) p.destroyForcibly()
        val text = stdout.await()
        val wall = System.currentTimeMillis() - t0
        val json = text.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        val err = when {
            !finished -> "timeout after ${timeoutMs}ms"
            json == null -> "no JSON output (exit ${p.exitValue()}): " + tail(errFile)
            json.has("error") -> json.optString("error")
            else -> null
        }
        Outcome(json, err, if (finished) p.exitValue() else null, wall)
    }

    private fun tail(f: File): String = runCatching {
        val t = f.readText(); if (t.length > 600) t.takeLast(600) else t
    }.getOrDefault("")

    companion object {
        fun throughputArgs(host: String, port: Int, scheme: String, t: TputParams, mid: String) = listOf(
            "throughput", "-server", "$host:$port", "-scheme", scheme,
            "-streams", t.streams.toString(), "-duration", "${t.durationS}s", "-cc", t.cc,
            "-download=${t.download}", "-upload=${t.upload}", "-mid", mid,
        )

        fun throughputTimeoutMs(t: TputParams) = (2L * t.durationS + 60) * 1000

        fun latencyArgs(host: String, httpPort: Int, udpPort: Int, durationS: Int, mid: String) = listOf(
            "latency", "-server", "$host:$httpPort", "-udp-port", udpPort.toString(),
            "-duration", "${durationS}s", "-mid", mid,
        )
    }
}

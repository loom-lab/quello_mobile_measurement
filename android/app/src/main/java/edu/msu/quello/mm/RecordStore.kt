package edu.msu.quello.mm

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * Durable local storage. Records are appended to spool/current.jsonl (fsync'd
 * for test records). "Sealing" gzips current.jsonl into outbox/<batch>.jsonl.gz,
 * which the uploader sends; after the server acknowledges, files move to sent/
 * and are kept keep_sent_days as an on-phone backup.
 *
 *   spool/current.jsonl  ->  outbox/<batch>.jsonl.gz  ->  sent/<batch>.jsonl.gz
 *                                             \->  rejected/ (server refused)
 */
class RecordStore(ctx: Context) {
    private val root = File(ctx.filesDir, "data")
    private val spool = File(root, "spool").apply { mkdirs() }
    val outbox = File(root, "outbox").apply { mkdirs() }
    private val sent = File(root, "sent").apply { mkdirs() }
    private val rejected = File(root, "rejected").apply { mkdirs() }
    private val current = File(spool, "current.jsonl")

    @Synchronized
    fun append(rec: JSONObject, durable: Boolean = false) {
        FileOutputStream(current, true).use { out ->
            out.write((rec.toString() + "\n").toByteArray())
            if (durable) out.fd.sync()
        }
    }

    /** Gzip current.jsonl into the outbox. Returns the new batch file, or null if empty. */
    @Synchronized
    fun seal(): File? {
        if (!current.exists() || current.length() == 0L) return null
        val id = batchId()
        val tmp = File(outbox, ".$id.tmp")
        GZIPOutputStream(FileOutputStream(tmp)).use { gz -> current.inputStream().use { it.copyTo(gz) } }
        FileOutputStream(tmp, true).use { it.fd.sync() }
        val dest = File(outbox, "$id.jsonl.gz")
        if (!tmp.renameTo(dest)) { tmp.delete(); return null }
        current.delete()
        return dest
    }

    @Synchronized
    fun sealIfLarge(maxKb: Int): File? = if (current.length() > maxKb * 1024L) seal() else null

    fun pending(): List<File> =
        outbox.listFiles { f -> f.name.endsWith(".jsonl.gz") }?.sortedBy { it.name } ?: emptyList()

    fun markSent(f: File) { f.renameTo(File(sent, f.name)) }
    fun markRejected(f: File) { f.renameTo(File(rejected, f.name)) }

    /** Delete acknowledged batches older than keepDays, or oldest-first if storage is tight. */
    fun prune(keepDays: Int, minFreeBytes: Long = 1L shl 30) {
        val cutoff = System.currentTimeMillis() - keepDays * 86_400_000L
        val files = sent.listFiles()?.sortedBy { it.name } ?: return
        for (f in files) {
            if (f.lastModified() < cutoff || root.usableSpace < minFreeBytes) f.delete()
        }
    }

    fun stats(): JSONObject {
        val p = pending()
        return JSONObject()
            .put("outbox_files", p.size)
            .put("outbox_bytes", p.sumOf { it.length() })
            .put("spool_bytes", if (current.exists()) current.length() else 0)
            .put("sent_files", sent.list()?.size ?: 0)
            .put("rejected_files", rejected.list()?.size ?: 0)
            .put("free_bytes", root.usableSpace)
    }

    private fun batchId(): String {
        val ts = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        return "$ts-${UUID.randomUUID().toString().take(8)}"
    }
}

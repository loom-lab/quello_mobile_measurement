package edu.msu.quello.mm

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import java.util.UUID

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Measurement service", NotificationManager.IMPORTANCE_LOW)
        )
        Graph.get(this)
    }
    companion object { const val CHANNEL = "measurement" }
}

/** Process-wide locks. */
object Locks {
    /** Held during any measurement or upload so they never overlap on the radio. */
    val net = Mutex()
}

/** Tiny service locator (keeps the app dependency-free). */
class Graph private constructor(val ctx: Context) {
    val prefs = Prefs(ctx)
    val config = ConfigRepo(ctx)
    val store = RecordStore(ctx)
    val radio = Radio(ctx)
    val locator = Locator(ctx)
    val runner = MsakRunner(ctx)
    val uploader = Uploader(prefs, store, config)
    val events = Records(this)
    val scheduler = Scheduler(this)

    companion object {
        @Volatile private var inst: Graph? = null
        fun get(ctx: Context): Graph = inst ?: synchronized(this) {
            inst ?: Graph(ctx.applicationContext).also { inst = it }
        }
    }
}

/** Builds the common envelope every record carries (see docs/DATA_SCHEMA.md). */
class Records(private val g: Graph) {
    fun envelope(type: String): JSONObject = JSONObject()
        .put("schema", SCHEMA)
        .put("type", type)
        .put("record_id", UUID.randomUUID().toString())
        .put("device_id", g.prefs.deviceId)
        .put("app_version", BuildConfig.VERSION_NAME)
        .put("config_version", g.config.get().version)
        .put("ts_ms", System.currentTimeMillis())
        .put("elapsed_realtime_ms", SystemClock.elapsedRealtime())
        .put("boot_count", Settings.Global.getInt(g.ctx.contentResolver, Settings.Global.BOOT_COUNT, -1))

    fun record(event: String, details: JSONObject = JSONObject()) {
        g.store.append(envelope("event").put("event", event).put("details", details), durable = true)
    }

    companion object { const val SCHEMA = 1 }
}

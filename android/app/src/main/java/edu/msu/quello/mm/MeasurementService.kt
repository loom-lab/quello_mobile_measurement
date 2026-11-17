package edu.msu.quello.mm

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

/**
 * Long-lived foreground service (type "location": we legitimately track
 * location, and unlike "dataSync" it has no daily runtime cap on Android 15).
 * It sleeps between ticks; AlarmManager wakes it, so the CPU can sleep.
 */
class MeasurementService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tickLock = Mutex()
    private lateinit var g: Graph

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val what = when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> "power_connected"
                Intent.ACTION_POWER_DISCONNECTED -> "power_disconnected"
                Intent.ACTION_BATTERY_LOW -> "power_battery_low"
                else -> return
            }
            g.events.record(what, Power.read(c).toJson())
            launchTick(what)
        }
    }

    override fun onCreate() {
        super.onCreate()
        g = Graph.get(this)
        goForeground()
        g.radio.start()
        registerReceiver(powerReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_LOW)
        })
        registerActivityTransitions()
        Uploader.schedulePeriodic(this)
        g.events.record("service_start", JSONObject().put("binary_present", g.runner.available()))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_RUN_LIGHT -> launchTick("manual", Scheduler.Force.LIGHT)
            ACTION_RUN_HEAVY -> launchTick("manual", Scheduler.Force.HEAVY)
            else -> launchTick(intent?.getStringExtra(EXTRA_TRIGGER) ?: "alarm")
        }
        return START_STICKY
    }

    private fun launchTick(trigger: String, force: Scheduler.Force = Scheduler.Force.NONE) {
        scope.launch {
            if (!tickLock.tryLock()) return@launch // a tick is already running; it will reschedule
            val wl = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quello:tick")
            wl.acquire(10 * 60_000L)
            var next = 5 * 60_000L
            try {
                next = g.scheduler.tick(trigger, force)
            } catch (e: Throwable) {
                Log.e(TAG, "tick failed", e)
                g.prefs.lastError = "tick: ${e.javaClass.simpleName}: ${e.message}"
                runCatching { g.events.record("error", JSONObject().put("where", "tick").put("error", e.toString())) }
            } finally {
                Alarms.schedule(this@MeasurementService, next)
                updateNotification(next)
                if (wl.isHeld) wl.release()
                tickLock.unlock()
            }
        }
    }

    private fun notification(text: String): Notification =
        Notification.Builder(this, App.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Quello measurement")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()

    private fun goForeground() {
        try {
            startForeground(NOTIF_ID, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (e: SecurityException) {
            // Location permission missing: a location-type FGS can't start. Open the app to fix.
            Log.e(TAG, "cannot start foreground service", e)
            g.prefs.lastError = "foreground service blocked: location permission missing"
            stopSelf()
        }
    }

    private fun updateNotification(nextMs: Long) {
        val p = g.scheduler.lastPlan
        val text = "${p?.mobility ?: "?"} · ${p?.power ?: "?"} · next in ${nextMs / 60_000} min · ${g.scheduler.lastSummary}"
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }

    @SuppressLint("MissingPermission")
    private fun registerActivityTransitions() {
        if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) return
        val transitions = listOf(
            ActivityTransition.Builder().setActivityType(DetectedActivity.IN_VEHICLE)
                .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER).build(),
            ActivityTransition.Builder().setActivityType(DetectedActivity.IN_VEHICLE)
                .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT).build(),
        )
        val pi = PendingIntent.getBroadcast(this, 2, Intent(this, ActivityReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        ActivityRecognition.getClient(this).requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), pi)
            .addOnFailureListener { Log.w(TAG, "activity transitions unavailable", it) }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(powerReceiver) }
        g.radio.stop()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "MeasurementService"
        private const val NOTIF_ID = 1
        const val ACTION_TICK = "edu.msu.quello.mm.TICK"
        const val ACTION_RUN_LIGHT = "edu.msu.quello.mm.RUN_LIGHT"
        const val ACTION_RUN_HEAVY = "edu.msu.quello.mm.RUN_HEAVY"
        const val EXTRA_TRIGGER = "trigger"

        fun start(ctx: Context, action: String = ACTION_TICK, trigger: String? = null) {
            ctx.startForegroundService(Intent(ctx, MeasurementService::class.java).setAction(action)
                .apply { trigger?.let { putExtra(EXTRA_TRIGGER, it) } })
        }
    }
}

object Alarms {
    fun schedule(ctx: Context, delayMs: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getForegroundService(ctx, 1,
            Intent(ctx, MeasurementService::class.java).setAction(MeasurementService.ACTION_TICK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val at = SystemClock.elapsedRealtime() + delayMs
        // AllowWhileIdle so ticks still fire in Doze (only possible when unplugged + still).
        if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
    }
}

/** Restart after reboot / app update. Requires the phone to have no lock-screen PIN (see docs). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val g = Graph.get(ctx)
        if (!g.prefs.provisioned) return
        g.events.record("boot", JSONObject().put("action", intent.action))
        MeasurementService.start(ctx, trigger = "boot")
    }
}

/** Activity Recognition transitions (IN_VEHICLE enter/exit) -> motion state + immediate re-plan. */
class ActivityReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!ActivityTransitionResult.hasResult(intent)) return
        val g = Graph.get(ctx)
        val res = ActivityTransitionResult.extractResult(intent) ?: return
        var changed = false
        for (e in res.transitionEvents) {
            if (e.activityType != DetectedActivity.IN_VEHICLE) continue
            val wall = System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - e.elapsedRealTimeNanos) / 1_000_000
            if (e.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER) g.prefs.inVehicleSince = wall
            else g.prefs.vehicleExitAt = wall
            changed = true
        }
        if (changed) {
            g.events.record("vehicle_transition", JSONObject()
                .put("in_vehicle_since", g.prefs.inVehicleSince).put("vehicle_exit_at", g.prefs.vehicleExitAt))
            runCatching { MeasurementService.start(ctx, trigger = "vehicle") }
        }
    }
}

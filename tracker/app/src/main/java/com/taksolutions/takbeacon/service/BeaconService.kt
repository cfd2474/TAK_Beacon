package com.taksolutions.takbeacon.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.taksolutions.takbeacon.BeaconApp
import com.taksolutions.takbeacon.BuildConfig
import com.taksolutions.takbeacon.R
import com.taksolutions.takbeacon.cot.Cot
import com.taksolutions.takbeacon.cot.Fix
import com.taksolutions.takbeacon.cot.Identity
import com.taksolutions.takbeacon.data.BeaconSettings
import com.taksolutions.takbeacon.data.ReportingMode
import com.taksolutions.takbeacon.data.EmergencyType
import com.taksolutions.takbeacon.geo.Coordinates
import com.taksolutions.takbeacon.net.NetworkWatcher
import com.taksolutions.takbeacon.net.UdpBroadcaster
import com.taksolutions.takbeacon.ui.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The tracker: a location foreground service that sends PLI to every enabled
 * server on the configured interval, sends emergencies, and steps aside while
 * ATAK is in the foreground (so the operator isn't on the map twice).
 */
class BeaconService : LifecycleService() {

    private val app by lazy { BeaconApp.from(this) }
    private lateinit var locationManager: LocationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var sos: VolumeSosDetector? = null
    private var network: NetworkWatcher? = null
    private var udp: UdpBroadcaster? = null

    @Volatile private var settings: BeaconSettings? = null
    /** Which fix is accurate enough to report (location confidence). Main thread only. */
    private val fixes = FixFilter()
    private var lastPliElapsed = 0L
    // Adaptive reporting: movement from the fixes, a report requested by a step up in
    // movement, and the course at the last report (for turns).
    private val motion = MotionTracker()
    @Volatile private var reportNow = false
    private var lastReportedCourse: Double? = null
    /** Stale time of the last report: the next one must come before it runs out. */
    private var lastStaleSeconds: Int? = null
    private var lastEmergencyElapsed = 0L
    private var lastNotificationText = ""

    private val listener = LocationListener { loc -> onLocation(loc) }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LocationManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!hasLocationPermission() || (intent?.action == ACTION_STOP && !started)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) begin()
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            ACTION_EMERGENCY -> intent.getStringExtra(EXTRA_EMERGENCY)
                ?.let { runCatching { EmergencyType.valueOf(it) }.getOrNull() }
                ?.let(::raiseEmergency)
            ACTION_CANCEL_EMERGENCY -> cancelEmergency()
        }
        return START_STICKY
    }

    private var started = false

    @SuppressLint("MissingPermission", "WakelockTimeout")
    private fun begin() {
        started = true
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification("Starting…"),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0,
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TAKBeacon:tracking").apply { acquire() }

        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (locationManager.allProviders.contains(provider)) {
                locationManager.requestLocationUpdates(provider, 1_000L, 0f, listener, Looper.getMainLooper())
            }
        }
        BeaconStatus.update { it.copy(runState = RunState.WAITING_FOR_FIX) }
        lifecycleScope.launch { app.settings.update { it.copy(wasRunning = true) } }

        network = NetworkWatcher(this).also { w ->
            w.start()
            lifecycleScope.launch { w.onSatellite.collect { sat -> BeaconStatus.update { it.copy(onSatellite = sat) } } }
        }

        lifecycleScope.launch {
            app.settings.settings.combine(app.servers.servers) { s, list -> s to list }.collect { (s, list) ->
                val prevSos = settings?.let { it.volumeSos && it.emergencyEnabled }
                settings = s
                app.connections.sync(list, lifecycleScope)
                val sosOn = s.volumeSos && s.emergencyEnabled
                if (prevSos != sosOn) toggleSos(sosOn)
                toggleUdp(s.udpBroadcast)
            }
        }
        lifecycleScope.launch { tickLoop() }
    }

    private suspend fun tickLoop() {
        while (lifecycleScope.isActive) {
            tick()
            delay(1_000)
        }
    }

    private fun tick() {
        val s = settings ?: return
        val now = SystemClock.elapsedRealtime()
        val fix = fixes.reportable(now, s.accuracyLimitM)
        val state = BeaconStatus.state.value
        val emergency = state.emergency
        val serverCount = app.servers.servers.value.count { it.enabled && !it.needsEnrollment }
        val onSatellite = state.onSatellite
        val runState = ReportPolicy.runState(
            s, serverCount, hasFix = fix != null, atakRunning = BeaconStatus.atakRunning,
            onSatellite = onSatellite, emergency = emergency != null,
        )
        val battery = batteryPct()
        val adaptive = s.reportingMode == ReportingMode.ADAPTIVE
        val interval = if (adaptive) {
            AdaptiveReportPolicy.intervalSeconds(motion.motion, battery, charging(), onSatellite,
                ReportPolicy.intervalSeconds(s, onSatellite = true))
        } else ReportPolicy.intervalSeconds(s, onSatellite)

        val sinceReportS = (now - lastPliElapsed) / 1000
        // Adaptive: movement starting, speeding up or turning reports at once (never over
        // satellite, whose rate is the slowest allowed).
        val early = adaptive && !onSatellite && fix != null && sinceReportS >= AdaptiveReportPolicy.MIN_GAP_S &&
            (reportNow || AdaptiveReportPolicy.turned(lastReportedCourse, fix.courseDeg, motion.speedMps, sinceReportS))
        val due = ReportPolicy.dueSeconds(interval, lastStaleSeconds)
        if (runState == RunState.TRANSMITTING && fix != null && (now - lastPliElapsed >= due * 1000L || early)) {
            lastPliElapsed = now
            reportNow = false
            lastReportedCourse = fix.courseDeg
            // A slower rate (satellite, or Adaptive while still) needs the marker to outlive it.
            val stale = if (onSatellite || adaptive) maxOf(s.staleSeconds, interval * 3) else s.staleSeconds
            lastStaleSeconds = stale
            send(Cot.pli(identity(s), fix, stale, battery))
            BeaconStatus.update { it.copy(lastSentMs = System.currentTimeMillis()) }
        }
        // Keep an active emergency alive on the map.
        val alertFix = if (emergency != null) emergencyFix(s) else null
        if (emergency != null && alertFix != null && now - lastEmergencyElapsed >= EMERGENCY_REPEAT_MS) {
            lastEmergencyElapsed = now
            send(Cot.emergency(identity(s), alertFix, emergency), priority = true)
        }
        BeaconStatus.update {
            it.copy(
                fix = fixes.shown(now, s.accuracyLimitM), fixReportable = fix != null, accuracyLimitM = s.accuracyLimitM,
                runState = runState, batteryPct = battery, effectiveIntervalSeconds = interval,
                motion = if (adaptive) motion.motion else null,
                udpError = if (s.udpBroadcast) udp?.lastError?.value else null,
            )
        }
        updateNotification(runState, s)
    }

    private fun onLocation(loc: Location) {
        val now = SystemClock.elapsedRealtime()
        val isGps = loc.provider == LocationManager.GPS_PROVIDER
        val fix = Fix(
            lat = loc.latitude,
            lon = loc.longitude,
            hae = if (loc.hasAltitude()) loc.altitude else null,
            ce = if (loc.hasAccuracy()) loc.accuracy.toDouble() else null,
            le = if (Build.VERSION.SDK_INT >= 26 && loc.hasVerticalAccuracy()) loc.verticalAccuracyMeters.toDouble() else null,
            speedMps = if (loc.hasSpeed()) loc.speed.toDouble() else null,
            courseDeg = if (loc.hasBearing()) loc.bearing.toDouble() else null,
            timeMs = loc.time,
            source = if (isGps) "GPS" else "NETWORK",
        )
        // Timed by when the fix was taken, not when it arrived: delivery jitter isn't speed.
        val fixedAt = if (loc.elapsedRealtimeNanos > 0) loc.elapsedRealtimeNanos / 1_000_000 else now
        val limit = settings?.accuracyLimitM ?: BeaconSettings.DEFAULT_ACCURACY_LIMIT_M
        val hadFix = fixes.reportable(now, limit) != null
        // Too inaccurate (over the confidence limit), or a network fix while GPS is better: not reported.
        if (fixes.offer(fix, isGps, fixedAt, now, limit)) {
            if (motion.update(fixedAt, fix.lat, fix.lon, fix.speedMps, fix.ce)) reportNow = true
            if (!hadFix) lastPliElapsed = 0L // report as soon as there is a good fix again
        }
        val reportable = fixes.reportable(now, limit) != null
        BeaconStatus.update { it.copy(fix = fixes.shown(now, limit), fixReportable = reportable, accuracyLimitM = limit) }
    }

    /** The best position for an emergency: the reportable one, otherwise any (better than none). */
    private fun emergencyFix(s: BeaconSettings): Fix? {
        val now = SystemClock.elapsedRealtime()
        return fixes.reportable(now, s.accuracyLimitM) ?: fixes.latest
    }

    private fun raiseEmergency(type: EmergencyType) {
        // Every route (screen, volume keys, intents, the ATAK plugin) arrives here.
        if (!app.emergencyEnabled) {
            Log.i("BeaconService", "emergency ignored: turned off by the managed configuration")
            return
        }
        BeaconStatus.update { it.copy(emergency = type) }
        lastEmergencyElapsed = 0L
        val s = settings
        val fix = s?.let(::emergencyFix)
        if (s != null && fix != null) {
            lastEmergencyElapsed = SystemClock.elapsedRealtime()
            send(Cot.emergency(identity(s), fix, type), priority = true)
            send(Cot.pli(identity(s), fix, s.staleSeconds, batteryPct()))
        }
        vibrate(longArrayOf(0, 400, 150, 400, 150, 400))
    }

    private fun cancelEmergency() {
        val s = settings
        val fix = s?.let(::emergencyFix)
        if (BeaconStatus.state.value.emergency != null && s != null && fix != null) {
            send(Cot.emergencyCancel(identity(s), fix), priority = true)
        }
        BeaconStatus.update { it.copy(emergency = null) }
        vibrate(longArrayOf(0, 120))
    }

    /**
     * To every TAK server and, when enabled, the UDP destination. [priority] marks
     * emergency alerts and cancels: sent first, and over UDP even in
     * "only when no server is connected" mode.
     */
    private fun send(xml: String, priority: Boolean = false) {
        app.connections.broadcast(xml, priority)
        val s = settings ?: return
        val udpWanted = s.udpBroadcast && (priority || !s.udpOnlyWhenDisconnected || app.connections.connectedCount() == 0)
        if (udpWanted) udp?.send(s.udpHost, s.udpPort, xml)
    }

    private fun toggleUdp(enabled: Boolean) {
        if (enabled && udp == null) {
            udp = runCatching { UdpBroadcaster().also { it.start(lifecycleScope) } }.getOrNull()
        } else if (!enabled && udp != null) {
            udp?.stop()
            udp = null
        }
    }

    private fun toggleSos(enabled: Boolean) {
        sos?.stop()
        sos = if (enabled) VolumeSosDetector(this) {
            ContextCompat.getMainExecutor(this).execute { raiseEmergency(EmergencyType.ALERT_911) }
        }.also { it.start() } else null
    }

    private fun identity(s: BeaconSettings) = Identity(
        uid = s.uid,
        callsign = s.callsign,
        team = s.team.cotName,
        role = s.role.cotName,
        type = s.pliCotType,
        device = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        os = Build.VERSION.SDK_INT.toString(),
        version = BuildConfig.VERSION_NAME,
    )

    private fun charging(): Boolean =
        getSystemService(BatteryManager::class.java)?.isCharging == true

    private fun batteryPct(): Int? =
        getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }

    private fun updateNotification(state: RunState, s: BeaconSettings) {
        val connected = app.connections.connectedCount()
        val text = when (state) {
            RunState.TRANSMITTING -> {
                val f = fixes.reportable(SystemClock.elapsedRealtime(), s.accuracyLimitM)
                (if (BeaconStatus.state.value.onSatellite) "Satellite · " else "") +
                    "${s.callsign} · $connected connected · " + (f?.let { Coordinates.format(it.lat, it.lon, s.coordFormat) } ?: "")
            }
            RunState.WAITING_FOR_FIX -> fixes.latest?.ce?.takeIf { it > s.accuracyLimitM }
                ?.let { "Location accuracy ±%.0f m is over the %d m limit: not reporting".format(it, s.accuracyLimitM) }
                ?: "Waiting for GPS fix"
            RunState.PAUSED_FOR_ATAK -> "Paused — ATAK is reporting your position"
            RunState.PAUSED_SATELLITE -> "Paused on satellite — satellite data is off in Settings"
            RunState.NO_SERVERS -> "No servers configured"
            RunState.STOPPED -> "Stopped"
        }.let { t -> BeaconStatus.state.value.emergency?.let { "EMERGENCY: ${it.label} · $t" } ?: t }
        val key = text + app.locked
        if (key == lastNotificationText) return
        lastNotificationText = key
        getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getBroadcast(
            this, 1, Intent(this, NotificationActionReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, BeaconApp.CHANNEL_TRACKING)
            .setSmallIcon(R.drawable.ic_stat_beacon)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .apply { if (!app.locked) addAction(0, getString(R.string.notif_stop), stop) }
            .build()
    }

    private fun vibrate(pattern: LongArray) {
        val v = if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        }
        v?.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun shutdown() {
        lifecycleScope.launch { app.settings.update { it.copy(wasRunning = false) } }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        locationManager.removeUpdates(listener)
        sos?.stop()
        sos = null
        network?.stop()
        network = null
        udp?.stop()
        udp = null
        app.connections.stopAll()
        wakeLock?.takeIf { it.isHeld }?.release()
        BeaconStatus.update { it.copy(runState = RunState.STOPPED, emergency = null, onSatellite = false) }
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val EMERGENCY_REPEAT_MS = 30_000L
        const val ACTION_START = "com.taksolutions.takbeacon.START"
        const val ACTION_STOP = "com.taksolutions.takbeacon.STOP"
        const val ACTION_EMERGENCY = "com.taksolutions.takbeacon.EMERGENCY"
        const val ACTION_CANCEL_EMERGENCY = "com.taksolutions.takbeacon.CANCEL_EMERGENCY"
        const val EXTRA_EMERGENCY = "emergency"

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, BeaconService::class.java).setAction(ACTION_START))

        fun stop(context: Context) {
            if (BeaconStatus.state.value.runState == RunState.STOPPED) return
            context.startService(Intent(context, BeaconService::class.java).setAction(ACTION_STOP))
        }

        fun emergency(context: Context, type: EmergencyType) = ContextCompat.startForegroundService(
            context, Intent(context, BeaconService::class.java).setAction(ACTION_EMERGENCY).putExtra(EXTRA_EMERGENCY, type.name),
        )

        fun cancelEmergency(context: Context) {
            if (BeaconStatus.state.value.runState == RunState.STOPPED) return
            context.startService(Intent(context, BeaconService::class.java).setAction(ACTION_CANCEL_EMERGENCY))
        }
    }
}

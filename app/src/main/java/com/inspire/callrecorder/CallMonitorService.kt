package com.inspire.callrecorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.inspire.callrecorder.Prefs.fetchLiveLocation
import com.inspire.callrecorder.Prefs.isActive
import com.inspire.callrecorder.Prefs.isLoggedIn
import com.inspire.callrecorder.Prefs.salepersonId
import java.util.concurrent.Executors

/**
 * Always-on foreground service handling BOTH jobs:
 *  - call monitoring: on each call end, kick off post-call recording upload.
 *  - live GPS: every 10 min, POST the salesperson's location (only while logged in).
 *
 * START_STICKY + an ongoing notification keep the process alive after the app is swiped
 * from Recents and let the OS restart it. It never records audio itself.
 */
class CallMonitorService : Service() {

    private lateinit var tm: TelephonyManager
    private var lastState = TelephonyManager.CALL_STATE_IDLE
    private var wasActive = false

    private var telephonyCallback: TelephonyCallback? = null
    private var phoneStateListener: PhoneStateListener? = null

    // Per-SIM listeners: each one only hears calls on its own SIM, which tells us the slot.
    private val perSimCallbacks = mutableListOf<Pair<TelephonyManager, Any>>()
    private var perSimSubIds: Set<Int> = emptySet()
    private val slotsThisCall = mutableSetOf<Int>()   // slots seen ringing/off-hook this call

    // --- GPS ---
    private val gpsHandler = Handler(Looper.getMainLooper())
    private val gpsIo = Executors.newSingleThreadExecutor()
    private var lastLocation: Location? = null
    private val locationListener = LocationListener { loc -> lastLocation = loc }
    private val gpsTick = object : Runnable {
        override fun run() {
            gpsIo.execute { safePingGps() }
            gpsHandler.postDelayed(this, Config.GPS_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        tm = getSystemService(TelephonyManager::class.java)
        if (!startAsForeground()) { stopSelf(); return }
        try { registerListener() } catch (e: Exception) { Log.e(TAG, "listener", e) }
        try { ensurePerSimListeners() } catch (e: Exception) { Log.e(TAG, "per-sim", e) }
        try { startLocationUpdates() } catch (e: Exception) { Log.e(TAG, "loc updates", e) }
        gpsHandler.postDelayed(gpsTick, Config.GPS_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startAsForeground()) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_GPS_NOW) gpsIo.execute { safePingGps() }
        try { ensurePerSimListeners() } catch (e: Exception) { Log.e(TAG, "per-sim", e) }
        return START_STICKY
    }

    // ---- call monitoring ----

    private fun registerListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) = onState(state)
            }
            telephonyCallback = cb
            tm.registerTelephonyCallback(mainExecutor, cb)
        } else {
            @Suppress("DEPRECATION")
            val l = object : PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) = onState(state)
            }
            phoneStateListener = l
            @Suppress("DEPRECATION")
            tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
        }
    }

    private fun onState(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK, TelephonyManager.CALL_STATE_RINGING ->
                wasActive = true
            TelephonyManager.CALL_STATE_IDLE ->
                if (wasActive && lastState != TelephonyManager.CALL_STATE_IDLE) {
                    wasActive = false
                    // Exactly one slot seen => that's the call's SIM. None or both => unknown.
                    val slot = slotsThisCall.singleOrNull()
                    slotsThisCall.clear()
                    CallEventProcessor.handleCallEnded(applicationContext, slot)
                }
        }
        lastState = state
    }

    /** (Re)register one call-state listener per active SIM if the SIM set changed. */
    private fun ensurePerSimListeners() {
        val sims = SimManager.activeSims(this)
        val ids = sims.map { it.subscriptionId }.toSet()
        if (ids == perSimSubIds) return
        unregisterPerSim()
        for (sim in sims) {
            val simTm = tm.createForSubscriptionId(sim.subscriptionId)
            val slot = sim.slotIndex
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) = onSimState(slot, state)
                }
                simTm.registerTelephonyCallback(mainExecutor, cb)
                perSimCallbacks.add(simTm to cb)
            } else {
                @Suppress("DEPRECATION")
                val l = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) =
                        onSimState(slot, state)
                }
                @Suppress("DEPRECATION")
                simTm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
                perSimCallbacks.add(simTm to l)
            }
        }
        perSimSubIds = ids
    }

    private fun onSimState(slot: Int, state: Int) {
        if (state == TelephonyManager.CALL_STATE_RINGING || state == TelephonyManager.CALL_STATE_OFFHOOK)
            slotsThisCall.add(slot)
    }

    private fun unregisterPerSim() {
        for ((simTm, cb) in perSimCallbacks) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cb is TelephonyCallback) {
                    simTm.unregisterTelephonyCallback(cb)
                } else if (cb is PhoneStateListener) {
                    @Suppress("DEPRECATION")
                    simTm.listen(cb, PhoneStateListener.LISTEN_NONE)
                }
            } catch (e: Exception) { /* ignore */ }
        }
        perSimCallbacks.clear()
        perSimSubIds = emptySet()
    }

    // ---- GPS ----

    private fun hasLocationPerm(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun startLocationUpdates() {
        if (!hasLocationPerm()) return
        val lm = getSystemService(LocationManager::class.java) ?: return
        // Keep a warm fix so each 10-min tick has something recent to send. Coarse is fine.
        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER, 5 * 60 * 1000L, 0f,
                    locationListener, Looper.getMainLooper()
                )
            }
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 5 * 60 * 1000L, 0f,
                    locationListener, Looper.getMainLooper()
                )
            }
        } catch (e: SecurityException) {
            // permission revoked mid-flight; ignore
        }
    }

    private fun currentLocation(): Location? {
        val lm = getSystemService(LocationManager::class.java) ?: return lastLocation
        val known = try {
            listOf(
                LocationManager.NETWORK_PROVIDER,
                LocationManager.GPS_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ).mapNotNull { p ->
                if (lm.isProviderEnabled(p)) lm.getLastKnownLocation(p) else null
            }.maxByOrNull { it.time }
        } catch (e: SecurityException) {
            null
        }
        return listOfNotNull(lastLocation, known).maxByOrNull { it.time }
    }

    /**
     * Best-effort precise fix: ask GPS for one fresh reading with a timeout; if it doesn't
     * arrive (indoors / no sky view), fall back to network, then to last-known. Runs on the
     * background gps executor, so blocking on the latch here is fine.
     */
    private fun requestFreshFix(timeoutMs: Long): Location? {
        if (!hasLocationPerm()) return null
        val lm = getSystemService(LocationManager::class.java) ?: return null
        val provider = when {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> return null
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: Location? = null
        val once = LocationListener { loc -> result = loc; latch.countDown() }
        Handler(Looper.getMainLooper()).post {
            try {
                lm.requestLocationUpdates(provider, 0L, 0f, once, Looper.getMainLooper())
            } catch (e: Exception) {
                latch.countDown()
            }
        }
        try {
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) { /* ignore */ }
        Handler(Looper.getMainLooper()).post {
            try { lm.removeUpdates(once) } catch (e: Exception) { /* ignore */ }
        }
        return result
    }

    /** Never let a GPS error propagate — an uncaught throw on the executor would crash the app. */
    private fun safePingGps() {
        try { pingGps() } catch (e: Exception) { Log.e(TAG, "pingGps", e) }
    }

    private fun pingGps() {
        val ctx = applicationContext
        // Nothing runs unless the user is Active, logged in, this user has GPS enabled, and perms hold.
        if (!ctx.isActive() || !ctx.isLoggedIn() || !ctx.fetchLiveLocation() || !hasLocationPerm()) return
        val loc = requestFreshFix(25_000L) ?: currentLocation() ?: return
        Api.postGps(ctx.salepersonId(), loc.latitude, loc.longitude)
    }

    // ---- foreground ----

    /** Returns true if we successfully entered the foreground; false means caller should stop. */
    private fun startAsForeground(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Inspire Tracker", NotificationManager.IMPORTANCE_MIN)
                        .apply { setShowBadge(false) }
                )
            } catch (e: Exception) { Log.e(TAG, "channel", e) }
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Inspire Tracker active")
            .setContentText(
                if (applicationContext.fetchLiveLocation()) "Monitoring calls and location"
                else "Monitoring calls"
            )
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()

        // Try the typed start; if the OS rejects the type (device/version quirk), fall back to a
        // plain foreground notification. Either way, a failure must not crash the app.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                if (hasLocationPerm()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                startForeground(NOTIF_ID, notif, type)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasLocationPerm()) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground typed failed, retrying plain", e)
        }
        return try {
            startForeground(NOTIF_ID, notif)
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        gpsHandler.removeCallbacks(gpsTick)
        unregisterPerSim()
        try {
            getSystemService(LocationManager::class.java)?.removeUpdates(locationListener)
        } catch (e: Exception) { /* ignore */ }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            telephonyCallback?.let { tm.unregisterTelephonyCallback(it) }
        } else {
            @Suppress("DEPRECATION")
            phoneStateListener?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "CallMonitorService"
        private const val CHANNEL_ID = "call_monitor"
        private const val NOTIF_ID = 1001
        const val ACTION_GPS_NOW = "com.inspire.callrecorder.GPS_NOW"

        fun start(ctx: Context) = launch(ctx, null)

        /** Ensure running and send one GPS ping immediately (used right after login). */
        fun pingNow(ctx: Context) = launch(ctx, ACTION_GPS_NOW)

        private fun launch(ctx: Context, action: String?) {
            val i = Intent(ctx, CallMonitorService::class.java)
            action?.let { i.action = it }
            // Starting a foreground service from the background is blocked on Android 12+
            // unless the app is battery-exempt (which the gate requires). Guard anyway so a
            // blocked start from a receiver can never crash the app.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (e: Exception) {
                // ignore: OS refused a background start; next foreground/boot start recovers it
            }
        }
    }
}

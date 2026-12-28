package com.shiftledger.focus

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class FocusGuardService : Service() {

    companion object {
        const val CHANNEL_ID = "shiftledger_focus_channel"
        const val NOTIFICATION_ID = 2001

        const val ACTION_START = "com.shiftledger.focus.START"
        const val ACTION_VIOLATION = "com.shiftledger.focus.VIOLATION"
        const val ACTION_STOP = "com.shiftledger.focus.STOP"
        const val ACTION_ALARM_PING = "com.shiftledger.focus.ALARM_PING"
        const val ACTION_STATUS_BROADCAST = "com.shiftledger.focus.STATUS_BROADCAST"

        const val EXTRA_BASE_URL = "base_url"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_REASON = "reason"
        const val EXTRA_STATE = "state"

        private const val PREFS_NAME = "shiftledger_focus_prefs"
        private const val KEY_ACTIVE = "active"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_SAW_LOCK = "saw_lock"

        private const val FIRESTORE_PATCH_BASE =
            "https://firestore.googleapis.com/v1/projects/digital-sol-jg33w/databases/ai-studio-shiftledger-2d514478-7ed1-43b4-b778-723b8a879c46/documents/phoneLocks"
        private const val FIREBASE_API_KEY = "AIzaSyBn5b_5vEYOOcrlQYjelyYCTuXO5KgtfQY"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var hasSeenLock: Boolean = false
            private set
    }

    private enum class PostResult {
        OK,
        REJECTED,
        NETWORK_ERROR
    }

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var lockCheckFuture: ScheduledFuture<*>? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var baseUrl: String = ""
    private var token: String = ""
    private var violated: Boolean = false
    @Volatile
    private var sawLockedScreen: Boolean = false

    private val systemLockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isRunning || violated) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    markLockedSeen()
                }
                Intent.ACTION_USER_PRESENT -> {
                    triggerViolation("Phone unlocked during active shift")
                }
                Intent.ACTION_SCREEN_ON -> {
                    checkUnlockState()
                }
            }
        }
    }

    private fun markLockedSeen() {
        sawLockedScreen = true
        hasSeenLock = true
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SAW_LOCK, true)
            .apply()
    }

    private fun saveSessionPrefs(active: Boolean, url: String, tok: String, sawLock: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ACTIVE, active)
            .putString(KEY_BASE_URL, url)
            .putString(KEY_TOKEN, tok)
            .putBoolean(KEY_SAW_LOCK, sawLock)
            .apply()
    }

    private fun clearSessionPrefs() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemLockReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(systemLockReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Handle OS restart of killed sticky service
        if (intent == null) {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val wasActive = prefs.getBoolean(KEY_ACTIVE, false)
            val savedUrl = prefs.getString(KEY_BASE_URL, "").orEmpty()
            val savedToken = prefs.getString(KEY_TOKEN, "").orEmpty()
            val savedSawLock = prefs.getBoolean(KEY_SAW_LOCK, false)

            if (!wasActive || savedUrl.isEmpty() || savedToken.isEmpty()) {
                stopSelf()
                return START_NOT_STICKY
            }

            baseUrl = savedUrl
            token = savedToken
            violated = false
            sawLockedScreen = savedSawLock
            hasSeenLock = savedSawLock
            isRunning = true

            startForeground(NOTIFICATION_ID, buildNotification("Phone Focus Active — Lock screen allowed"))
            acquireLocks()

            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (savedSawLock && !km.isKeyguardLocked && pm.isInteractive) {
                triggerViolation("Phone unlocked during active shift")
            } else {
                startTimersOnly()
            }
            return START_STICKY
        }

        when (intent.action) {
            ACTION_START -> {
                baseUrl = intent.getStringExtra(EXTRA_BASE_URL)?.trimEnd('/') ?: ""
                token = intent.getStringExtra(EXTRA_TOKEN) ?: ""
                violated = false
                sawLockedScreen = false
                hasSeenLock = false
                if (baseUrl.isEmpty() || token.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                saveSessionPrefs(true, baseUrl, token, false)
                startForeground(NOTIFICATION_ID, buildNotification("Connecting to ShiftLedger PC..."))
                acquireLocks()
                isRunning = true
                broadcastState("connecting", "")
                startLockAndHeartbeat()
            }
            ACTION_VIOLATION -> {
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "Left ShiftLedger Focus"
                triggerViolation(reason)
            }
            ACTION_ALARM_PING -> {
                if (isRunning && !violated) {
                    acquireLocks()
                    checkUnlockState()
                    if (!violated) {
                        scheduleNextAlarmPing()
                        executor.execute {
                            val res = postJson("$baseUrl/phone-focus/heartbeat", JSONObject().apply {
                                put("token", token)
                            })
                            if (res == PostResult.REJECTED) {
                                triggerViolation("QR session expired on PC")
                            }
                        }
                    }
                }
            }
            ACTION_STOP -> {
                stopGuard()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!isRunning || violated) return
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!km.isKeyguardLocked) {
            triggerViolation("ShiftLedger Focus app closed from recents")
        }
    }

    private fun checkUnlockState() {
        if (!isRunning || violated) return
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lockedNow = km.isKeyguardLocked || !pm.isInteractive

        if (lockedNow) {
            if (!sawLockedScreen) markLockedSeen()
            return
        }

        if (sawLockedScreen && !km.isKeyguardLocked && pm.isInteractive) {
            triggerViolation("Phone unlocked during active shift")
        }
    }

    private fun startLockAndHeartbeat() {
        heartbeatFuture?.cancel(false)
        lockCheckFuture?.cancel(false)

        executor.execute {
            val cloudOk = patchCloudPhoneLock(token, "locked", "Android Companion Focus Lock started")
            val res = postJson("$baseUrl/phone-focus/event", JSONObject().apply {
                put("token", token)
                put("event", "lock")
                put("reason", "Android Companion Focus Lock started")
            })
            if (res == PostResult.OK || cloudOk) {
                if (isRunning && !violated) {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIFICATION_ID, buildNotification("Phone Focus Active — Lock screen allowed"))
                    broadcastState("locked", "")
                }
            } else if (res == PostResult.REJECTED) {
                triggerViolation("QR code expired. Generate a fresh QR on your PC.")
            } else {
                triggerViolation("Cannot reach PC ($baseUrl). Check internet or Wi-Fi.")
            }
        }

        startTimersOnly()
    }

    private fun startTimersOnly() {
        heartbeatFuture?.cancel(false)
        lockCheckFuture?.cancel(false)

        // Keep connection alive while locked; also check unlock state on every heartbeat
        heartbeatFuture = executor.scheduleAtFixedRate({
            if (!isRunning || violated) return@scheduleAtFixedRate
            checkUnlockState()
            if (violated) return@scheduleAtFixedRate
            val res = postJson("$baseUrl/phone-focus/heartbeat", JSONObject().apply {
                put("token", token)
            })
            if (res == PostResult.REJECTED) {
                triggerViolation("QR session expired on PC")
            }
        }, 5, 5, TimeUnit.SECONDS)

        // Fast 500ms unlock check so unlocking triggers PC pause within ~1 second
        lockCheckFuture = executor.scheduleAtFixedRate({
            checkUnlockState()
        }, 500, 500, TimeUnit.MILLISECONDS)

        scheduleNextAlarmPing()
    }

    private fun getAlarmPendingIntent(): PendingIntent {
        val intent = Intent(this, FocusGuardService::class.java).apply {
            action = ACTION_ALARM_PING
        }
        return PendingIntent.getService(
            this,
            2002,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun scheduleNextAlarmPing() {
        if (!isRunning || violated) return
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = SystemClock.elapsedRealtime() + 20_000L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, getAlarmPendingIntent())
        } else {
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, getAlarmPendingIntent())
        }
    }

    private fun cancelAlarmPing() {
        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(getAlarmPendingIntent())
        }
    }

    private fun triggerViolation(reason: String) {
        if (violated) return
        violated = true
        isRunning = false
        hasSeenLock = false
        clearSessionPrefs()
        cancelAlarmPing()
        heartbeatFuture?.cancel(false)
        lockCheckFuture?.cancel(false)

        val currentBase = baseUrl
        val currentToken = token

        broadcastState("violated", reason)

        // Keep Foreground Service + WakeLock + WifiLock alive UNTIL PC receives violation!
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification("Phone unlocked — pausing PC shift..."))
        }

        Thread {
            var delivered = false
            var lastError = ""
            try {
                if (currentToken.isNotEmpty()) {
                    for (attempt in 1..15) {
                        val cloudOk = patchCloudPhoneLock(currentToken, "violated", reason)
                        val (res, errMsg) = if (currentBase.isNotEmpty()) {
                            postJsonWithError("$currentBase/phone-focus/event", JSONObject().apply {
                                put("token", currentToken)
                                put("event", "violation")
                                put("reason", reason)
                            })
                        } else {
                            Pair(PostResult.NETWORK_ERROR, "")
                        }
                        if (cloudOk || res == PostResult.OK || res == PostResult.REJECTED) {
                            delivered = true
                            break
                        }
                        lastError = errMsg
                        broadcastState("violated", "$reason (Syncing PC #$attempt...)")
                        try { Thread.sleep(1000) } catch (_: Exception) {}
                    }
                }
            } finally {
                if (delivered) {
                    broadcastState("violated", "$reason — PC paused!")
                } else if (lastError.isNotEmpty()) {
                    broadcastState("violated", "$reason (PC unreachable: $lastError)")
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                releaseLocks()
                stopSelf()
            }
        }.start()
    }

    private fun stopGuard() {
        isRunning = false
        hasSeenLock = false
        clearSessionPrefs()
        cancelAlarmPing()
        heartbeatFuture?.cancel(false)
        lockCheckFuture?.cancel(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        releaseLocks()
        broadcastState("idle", "")
        stopSelf()
    }

    private fun patchCloudPhoneLock(tok: String, status: String, reason: String): Boolean {
        return try {
            val safeTok = java.net.URLEncoder.encode(tok, "UTF-8")
            val urlStr =
                "$FIRESTORE_PATCH_BASE/$safeTok?updateMask.fieldPaths=status&updateMask.fieldPaths=reason&updateMask.fieldPaths=updatedAtIso&key=$FIREBASE_API_KEY"
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("X-HTTP-Method-Override", "PATCH")
                connectTimeout = 5000
                readTimeout = 5000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json")
            }
            val nowIso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(java.util.Date())
            val body = JSONObject().apply {
                put("fields", JSONObject().apply {
                    put("status", JSONObject().put("stringValue", status))
                    put("reason", JSONObject().put("stringValue", reason.take(180)))
                    put("updatedAtIso", JSONObject().put("stringValue", nowIso))
                })
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    private fun findWifiNetwork(): Network? {
        return runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return net
                }
            }
            null
        }.getOrNull()
    }

    private fun postJson(urlStr: String, body: JSONObject): PostResult {
        return postJsonWithError(urlStr, body).first
    }

    private fun postJsonWithError(urlStr: String, body: JSONObject): Pair<PostResult, String> {
        return try {
            val url = URL(urlStr)
            val wifiNet = findWifiNetwork()
            val conn = ((wifiNet?.openConnection(url) ?: url.openConnection()) as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 5000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Connection", "close")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
            }
            val code = conn.responseCode
            val responseText = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()
                    ?.readText()
                    .orEmpty()
            }.getOrDefault("")
            conn.disconnect()

            if (code == 403 || responseText.contains("\"ok\":false")) {
                Pair(PostResult.REJECTED, "HTTP $code")
            } else if (code in 200..299) {
                Pair(PostResult.OK, "")
            } else {
                Pair(PostResult.NETWORK_ERROR, "HTTP $code")
            }
        } catch (e: Exception) {
            Pair(PostResult.NETWORK_ERROR, e.javaClass.simpleName + ": " + (e.message ?: "error"))
        }
    }

    private fun broadcastState(state: String, reason: String) {
        sendBroadcast(Intent(ACTION_STATUS_BROADCAST).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_REASON, reason)
        })
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShiftLedger::FocusWakeLock")
            wakeLock?.acquire(12 * 60 * 60 * 1000L)
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "ShiftLedger::FocusWifiLock")
            wifiLock?.acquire()
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ShiftLedger Focus Lock",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps ShiftLedger phone focus active while screen is locked"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ShiftLedger Focus Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(systemLockReceiver)
        } catch (_: Exception) {
        }
        cancelAlarmPing()
        heartbeatFuture?.cancel(false)
        lockCheckFuture?.cancel(false)
        releaseLocks()
        executor.shutdown()
        isRunning = false
        hasSeenLock = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

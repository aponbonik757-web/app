package com.shiftledger.focus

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
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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
        const val ACTION_STATUS_BROADCAST = "com.shiftledger.focus.STATUS_BROADCAST"

        const val EXTRA_BASE_URL = "base_url"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_REASON = "reason"
        const val EXTRA_STATE = "state"

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var lockCheckFuture: ScheduledFuture<*>? = null
    private var wakeLock: PowerManager.WakeLock? = null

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
                    sawLockedScreen = true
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
        when (intent?.action) {
            ACTION_START -> {
                baseUrl = intent.getStringExtra(EXTRA_BASE_URL)?.trimEnd('/') ?: ""
                token = intent.getStringExtra(EXTRA_TOKEN) ?: ""
                violated = false
                sawLockedScreen = false
                if (baseUrl.isEmpty() || token.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID, buildNotification("Phone Focus Active — Lock screen allowed"))
                acquireWakeLock()
                isRunning = true
                broadcastState("locked", "")
                startLockAndHeartbeat()
            }
            ACTION_VIOLATION -> {
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "Left ShiftLedger Focus"
                triggerViolation(reason)
            }
            ACTION_STOP -> {
                stopGuard()
            }
        }
        return START_NOT_STICKY
    }

    private fun checkUnlockState() {
        if (!isRunning || violated) return
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lockedNow = km.isKeyguardLocked || !pm.isInteractive

        if (lockedNow) {
            sawLockedScreen = true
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
            val ok = postJson("$baseUrl/phone-focus/event", JSONObject().apply {
                put("token", token)
                put("event", "lock")
                put("reason", "Android Companion Focus Lock started")
            })
            if (!ok) {
                triggerViolation("Could not reach ShiftLedger PC (check Wi-Fi)")
            }
        }

        heartbeatFuture = executor.scheduleAtFixedRate({
            if (!isRunning || violated) return@scheduleAtFixedRate
            val ok = postJson("$baseUrl/phone-focus/heartbeat", JSONObject().apply {
                put("token", token)
            })
            if (!ok) {
                triggerViolation("QR session expired or disconnected from PC")
            }
        }, 4, 4, TimeUnit.SECONDS)

        // Reliable 1.5s poll so unlock is caught on all OEM ROMs (even swipe-to-unlock or fingerprint)
        lockCheckFuture = executor.scheduleAtFixedRate({
            checkUnlockState()
        }, 1500, 1500, TimeUnit.MILLISECONDS)
    }

    private fun triggerViolation(reason: String) {
        if (violated) return
        violated = true
        isRunning = false
        heartbeatFuture?.cancel(false)
        lockCheckFuture?.cancel(false)

        val currentBase = baseUrl
        val currentToken = token
        executor.execute {
            if (currentBase.isNotEmpty() && currentToken.isNotEmpty()) {
                postJson("$currentBase/phone-focus/event", JSONObject().apply {
                    put("token", currentToken)
                    put("event", "violation")
                    put("reason", reason)
                })
            }
        }

        broadcastState("violated", reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        releaseWakeLock()
        stopSelf()
    }

    private fun stopGuard() {
        isRunning = false
        heartbeatFuture?.cancel(false)
        lockCheckFuture?.cancel(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        releaseWakeLock()
        broadcastState("idle", "")
        stopSelf()
    }

    private fun postJson(urlStr: String, body: JSONObject): Boolean {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3500
                readTimeout = 3500
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
            }
            val code = conn.responseCode
            val responseText = runCatching {
                conn.inputStream.bufferedReader().readText()
            }.getOrDefault("")
            conn.disconnect()
            if (code !in 200..299) return false
            if (responseText.contains("\"ok\":false")) return false
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun broadcastState(state: String, reason: String) {
        sendBroadcast(Intent(ACTION_STATUS_BROADCAST).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_REASON, reason)
        })
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShiftLedger::FocusWakeLock")
        wakeLock?.acquire(12 * 60 * 60 * 1000L)
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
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
        heartbeatFuture?.cancel(false)
        lockCheckFuture?.cancel(false)
        releaseWakeLock()
        executor.shutdownNow()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

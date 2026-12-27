package com.shiftledger.focus

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : AppCompatActivity() {

    private lateinit var statusBadge: TextView
    private lateinit var statusDetail: TextView
    private lateinit var scanQrBtn: Button
    private lateinit var connectUrlBtn: Button
    private lateinit var stopFocusBtn: Button
    private lateinit var manualUrlInput: EditText

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        handleScannedUrl(contents)
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != FocusGuardService.ACTION_STATUS_BROADCAST) return
            val state = intent.getStringExtra(FocusGuardService.EXTRA_STATE) ?: "idle"
            val reason = intent.getStringExtra(FocusGuardService.EXTRA_REASON) ?: ""
            updateUi(state, reason)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusBadge = findViewById(R.id.statusBadge)
        statusDetail = findViewById(R.id.statusDetail)
        scanQrBtn = findViewById(R.id.scanQrBtn)
        connectUrlBtn = findViewById(R.id.connectUrlBtn)
        stopFocusBtn = findViewById(R.id.stopFocusBtn)
        manualUrlInput = findViewById(R.id.manualUrlInput)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        scanQrBtn.setOnClickListener {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Scan the ShiftLedger Phone Focus QR on your PC")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            qrLauncher.launch(options)
        }

        connectUrlBtn.setOnClickListener {
            val url = manualUrlInput.text.toString().trim()
            if (url.isNotEmpty()) {
                handleScannedUrl(url)
            }
        }

        stopFocusBtn.setOnClickListener {
            startService(Intent(this, FocusGuardService::class.java).apply {
                action = FocusGuardService.ACTION_VIOLATION
                putExtra(FocusGuardService.EXTRA_REASON, "Focus stopped manually on phone")
            })
        }

        updateUi(if (FocusGuardService.isRunning) "locked" else "idle", "")
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(FocusGuardService.ACTION_STATUS_BROADCAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        if (FocusGuardService.isRunning) {
            updateUi("locked", "")
        }
    }

    override fun onPause() {
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: Exception) {
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!FocusGuardService.isRunning || isChangingConfigurations) return

        // Distinguish screen lock (keep running!) from leaving to another app while unlocked (pause!)
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!km.isKeyguardLocked) {
            startService(Intent(this, FocusGuardService::class.java).apply {
                action = FocusGuardService.ACTION_VIOLATION
                putExtra(FocusGuardService.EXTRA_REASON, "Left ShiftLedger Focus while phone unlocked")
            })
        }
    }

    private fun handleScannedUrl(rawUrl: String) {
        val parsed = runCatching { Uri.parse(rawUrl) }.getOrNull()
        val token = parsed?.getQueryParameter("token").orEmpty()
        val scheme = parsed?.scheme
        val host = parsed?.host
        val port = parsed?.port ?: -1

        if (scheme.isNullOrEmpty() || host.isNullOrEmpty() || token.isEmpty()) {
            updateUi("violated", "Invalid ShiftLedger QR URL")
            return
        }

        val baseUrl = if (port > 0) "$scheme://$host:$port" else "$scheme://$host"
        val serviceIntent = Intent(this, FocusGuardService::class.java).apply {
            action = FocusGuardService.ACTION_START
            putExtra(FocusGuardService.EXTRA_BASE_URL, baseUrl)
            putExtra(FocusGuardService.EXTRA_TOKEN, token)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        updateUi("locked", "")
    }

    private fun updateUi(state: String, reason: String) {
        when (state) {
            "locked" -> {
                statusBadge.text = "FOCUS LOCKED"
                statusBadge.setTextColor(0xFF34D399.toInt())
                statusDetail.text =
                    "You can lock your phone screen now — your PC shift will stay running. Unlocking the phone or leaving this app will immediately pause your PC shift."
                scanQrBtn.visibility = View.GONE
                manualUrlInput.visibility = View.GONE
                connectUrlBtn.visibility = View.GONE
                stopFocusBtn.visibility = View.VISIBLE
            }
            "violated" -> {
                statusBadge.text = "FOCUS BROKEN — PC PAUSED"
                statusBadge.setTextColor(0xFFFB7185.toInt())
                statusDetail.text =
                    (if (reason.isNotEmpty()) "$reason. " else "") +
                        "Scan a fresh QR code on your PC to resume."
                scanQrBtn.visibility = View.VISIBLE
                manualUrlInput.visibility = View.VISIBLE
                connectUrlBtn.visibility = View.VISIBLE
                stopFocusBtn.visibility = View.GONE
            }
            else -> {
                statusBadge.text = "READY TO SCAN"
                statusBadge.setTextColor(0xFFFBBF24.toInt())
                statusDetail.text =
                    "Connect to the same Wi-Fi as your PC, then scan the ShiftLedger Phone Focus QR code."
                scanQrBtn.visibility = View.VISIBLE
                manualUrlInput.visibility = View.VISIBLE
                connectUrlBtn.visibility = View.VISIBLE
                stopFocusBtn.visibility = View.GONE
            }
        }
    }
}

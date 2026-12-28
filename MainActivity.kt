package com.shiftledger.focus

import android.Manifest
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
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
    private lateinit var enableAdminBtn: Button
    private lateinit var enableBatteryBtn: Button
    private lateinit var scanQrBtn: Button
    private lateinit var connectUrlBtn: Button
    private lateinit var stopFocusBtn: Button
    private lateinit var manualUrlInput: EditText

    private lateinit var dpm: DevicePolicyManager
    private lateinit var adminComponent: ComponentName
    private val mainHandler = Handler(Looper.getMainLooper())

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        handleScannedUrl(contents)
    }

    private val adminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshAdminButton()
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private var pendingAutoLock: Boolean = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != FocusGuardService.ACTION_STATUS_BROADCAST) return
            val state = intent.getStringExtra(FocusGuardService.EXTRA_STATE) ?: "idle"
            val reason = intent.getStringExtra(FocusGuardService.EXTRA_REASON) ?: ""
            updateUi(state, reason)
            if (state == "locked" && pendingAutoLock) {
                pendingAutoLock = false
                if (dpm.isAdminActive(adminComponent)) {
                    mainHandler.postDelayed({
                        if (FocusGuardService.isRunning) {
                            runCatching { dpm.lockNow() }
                        }
                    }, 300)
                }
            } else if (state == "violated" || state == "idle") {
                pendingAutoLock = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        adminComponent = ComponentName(this, ShiftLedgerDeviceAdminReceiver::class.java)

        statusBadge = findViewById(R.id.statusBadge)
        statusDetail = findViewById(R.id.statusDetail)
        enableAdminBtn = findViewById(R.id.enableAdminBtn)
        enableBatteryBtn = findViewById(R.id.enableBatteryBtn)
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

        requestBatteryExemptionIfNeeded()

        enableAdminBtn.setOnClickListener {
            requestDeviceAdmin()
        }

        enableBatteryBtn.setOnClickListener {
            requestBatteryExemption()
        }

        scanQrBtn.setOnClickListener {
            if (!dpm.isAdminActive(adminComponent)) {
                requestDeviceAdmin()
                return@setOnClickListener
            }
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

        refreshAdminButton()
        updateUi(if (FocusGuardService.isRunning) "locked" else "idle", "")
    }

    private fun requestBatteryExemptionIfNeeded() {
        // Handled via dedicated button so Android 13+ notification dialog never blocks it
        refreshAdminButton()
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            refreshAdminButton()
            return
        }
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        }.isSuccess
        if (!opened) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun requestDeviceAdmin() {
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Allows ShiftLedger Focus to automatically lock your phone screen right after scanning the PC QR code."
            )
        }
        adminLauncher.launch(intent)
    }

    private fun refreshAdminButton() {
        val active = dpm.isAdminActive(adminComponent)
        enableAdminBtn.visibility = if (active) View.GONE else View.VISIBLE
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        enableBatteryBtn.visibility = if (batteryOk) View.GONE else View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        refreshAdminButton()
        val filter = IntentFilter(FocusGuardService.ACTION_STATUS_BROADCAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        if (FocusGuardService.isRunning) {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (FocusGuardService.hasSeenLock && !km.isKeyguardLocked) {
                startService(Intent(this, FocusGuardService::class.java).apply {
                    action = FocusGuardService.ACTION_VIOLATION
                    putExtra(FocusGuardService.EXTRA_REASON, "Phone unlocked during active shift")
                })
            } else {
                updateUi("locked", "")
            }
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

        // Wait 450ms so DevicePolicyManager.lockNow() / power-button state settles before checking
        mainHandler.postDelayed({
            if (!FocusGuardService.isRunning) return@postDelayed
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val screenStillAwake = pm.isInteractive
            if (!km.isKeyguardLocked && screenStillAwake) {
                startService(Intent(this, FocusGuardService::class.java).apply {
                    action = FocusGuardService.ACTION_VIOLATION
                    putExtra(FocusGuardService.EXTRA_REASON, "Left ShiftLedger Focus while phone unlocked")
                })
            }
        }, 450)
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
        pendingAutoLock = true
        val serviceIntent = Intent(this, FocusGuardService::class.java).apply {
            action = FocusGuardService.ACTION_START
            putExtra(FocusGuardService.EXTRA_BASE_URL, baseUrl)
            putExtra(FocusGuardService.EXTRA_TOKEN, token)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        updateUi("connecting", "")
    }

    private fun updateUi(state: String, reason: String) {
        when (state) {
            "connecting" -> {
                statusBadge.text = "CONNECTING TO PC..."
                statusBadge.setTextColor(0xFF38BDF8.toInt())
                statusDetail.text =
                    "Linking with ShiftLedger PC. Phone will lock automatically once PC confirms..."
                enableAdminBtn.visibility = View.GONE
                enableBatteryBtn.visibility = View.GONE
                scanQrBtn.visibility = View.GONE
                manualUrlInput.visibility = View.GONE
                connectUrlBtn.visibility = View.GONE
                stopFocusBtn.visibility = View.VISIBLE
            }
            "locked" -> {
                statusBadge.text = "FOCUS LOCKED"
                statusBadge.setTextColor(0xFF34D399.toInt())
                statusDetail.text =
                    "Phone screen is locked for your work shift. Unlocking the phone will immediately pause your PC shift."
                enableAdminBtn.visibility = View.GONE
                enableBatteryBtn.visibility = View.GONE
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
                refreshAdminButton()
                scanQrBtn.visibility = View.VISIBLE
                manualUrlInput.visibility = View.VISIBLE
                connectUrlBtn.visibility = View.VISIBLE
                stopFocusBtn.visibility = View.GONE
            }
            else -> {
                statusBadge.text = "READY TO SCAN"
                statusBadge.setTextColor(0xFFFBBF24.toInt())
                statusDetail.text =
                    "Connect to the same Wi-Fi as your PC, enable Auto Screen Lock, then scan the ShiftLedger Phone Focus QR code."
                refreshAdminButton()
                scanQrBtn.visibility = View.VISIBLE
                manualUrlInput.visibility = View.VISIBLE
                connectUrlBtn.visibility = View.VISIBLE
                stopFocusBtn.visibility = View.GONE
            }
        }
    }
}

package com.koalamacrobar

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.koalamacrobar.data.MacroRepository
import com.koalamacrobar.overlay.FloatingOverlayService
import com.koalamacrobar.service.MacroAccessibilityService
import com.koalamacrobar.service.MacroExecutionBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repository: MacroRepository

    private lateinit var overlayStatusText: TextView
    private lateinit var a11yStatusText: TextView
    private lateinit var batteryStatusText: TextView
    private lateinit var notifStatusText: TextView
    private lateinit var toggleOverlayButton: Button
    private lateinit var jsonPathText: TextView
    private lateinit var jsonEditor: EditText

    private var flowJob: Job? = null

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissionStatuses()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repository = MacroRepository.getInstance(this)

        overlayStatusText = findViewById(R.id.tvOverlayStatus)
        a11yStatusText = findViewById(R.id.tvA11yStatus)
        batteryStatusText = findViewById(R.id.tvBatteryStatus)
        notifStatusText = findViewById(R.id.tvNotifStatus)
        toggleOverlayButton = findViewById(R.id.btnToggleOverlay)
        jsonPathText = findViewById(R.id.tvJsonPath)
        jsonEditor = findViewById(R.id.etMacrosJson)

        jsonPathText.text = repository.getFilePath()

        findViewById<Button>(R.id.btnGrantOverlay).setOnClickListener {
            openOverlaySettings()
        }

        findViewById<Button>(R.id.btnGrantA11y).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnGrantBattery).setOnClickListener {
            requestBatteryExemption()
        }

        findViewById<Button>(R.id.btnGrantNotif).setOnClickListener {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        toggleOverlayButton.setOnClickListener {
            if (FloatingOverlayService.isRunning.value) {
                FloatingOverlayService.stop(this)
            } else {
                startOverlayIfPermitted(startCalibration = false)
            }
        }

        findViewById<Button>(R.id.btnLaunchCalibration).setOnClickListener {
            startOverlayIfPermitted(startCalibration = true)
        }

        findViewById<Button>(R.id.btnSaveJson).setOnClickListener {
            val result = repository.saveRawJson(jsonEditor.text.toString())
            result.onSuccess {
                FloatingOverlayService.reloadMacros(this)
                Toast.makeText(this, "Saved macros.json", Toast.LENGTH_SHORT).show()
            }.onFailure { error ->
                Toast.makeText(
                    this,
                    "Invalid JSON: ${error.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        findViewById<Button>(R.id.btnReloadJson).setOnClickListener {
            repository.reload().onSuccess {
                jsonEditor.setText(repository.readRawJson())
                FloatingOverlayService.reloadMacros(this)
                Toast.makeText(this, "Reloaded macros.json", Toast.LENGTH_SHORT).show()
            }.onFailure { error ->
                Toast.makeText(this, "Reload failed: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }

        findViewById<Button>(R.id.btnResetJson).setOnClickListener {
            repository.resetToDefault()
            jsonEditor.setText(repository.readRawJson())
            FloatingOverlayService.reloadMacros(this)
            Toast.makeText(this, "Reset to default macros.json", Toast.LENGTH_SHORT).show()
        }

        observeStates()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatuses()
        jsonEditor.setText(repository.readRawJson())
    }

    override fun onDestroy() {
        flowJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun observeStates() {
        flowJob?.cancel()
        flowJob = uiScope.launch {
            launch {
                FloatingOverlayService.isRunning.collectLatest { running ->
                    toggleOverlayButton.text = if (running) {
                        getString(R.string.btn_stop_floating_bar)
                    } else {
                        getString(R.string.btn_start_floating_bar)
                    }
                }
            }
            launch {
                MacroExecutionBridge.serviceConnected.collectLatest {
                    refreshPermissionStatuses()
                }
            }
            launch {
                repository.configFlow.collectLatest {
                    if (!jsonEditor.hasFocus()) {
                        jsonEditor.setText(repository.readRawJson())
                    }
                }
            }
        }
    }

    private fun startOverlayIfPermitted(startCalibration: Boolean) {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Please enable 'Display over other apps' first.",
                Toast.LENGTH_LONG
            ).show()
            openOverlaySettings()
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (startCalibration) {
            FloatingOverlayService.startCalibration(this)
        } else {
            FloatingOverlayService.start(this)
        }
    }

    private fun refreshPermissionStatuses() {
        val overlayGranted = Settings.canDrawOverlays(this)
        setStatusBadge(overlayStatusText, overlayGranted, "Granted", "Required")

        val a11yEnabled = MacroExecutionBridge.isConnected() || isAccessibilityEnabledInSettings()
        setStatusBadge(a11yStatusText, a11yEnabled, "Enabled", "Disabled")

        val powerManager = getSystemService(PowerManager::class.java)
        val batteryIgnored = powerManager.isIgnoringBatteryOptimizations(packageName)
        setStatusBadge(batteryStatusText, batteryIgnored, "Unrestricted", "Optimized")

        val notifGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        setStatusBadge(notifStatusText, notifGranted, "Granted", "Optional")
    }

    private fun setStatusBadge(view: TextView, ok: Boolean, okText: String, failText: String) {
        view.text = if (ok) okText else failText
        view.setTextColor(if (ok) 0xFF34D399.toInt() else 0xFFFBBF24.toInt())
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Already exempted from battery optimization.", Toast.LENGTH_SHORT)
                .show()
            return
        }
        val directIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        runCatching {
            startActivity(directIntent)
        }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun isAccessibilityEnabledInSettings(): Boolean {
        val expectedComponent = ComponentName(this, MacroAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        return enabledServices.split(':')
            .mapNotNull { ComponentName.unflattenFromString(it) }
            .any { it == expectedComponent }
    }
}

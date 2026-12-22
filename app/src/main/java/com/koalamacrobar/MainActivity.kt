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
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.koalamacrobar.data.MacroRepository
import com.koalamacrobar.explore.DriveAuthException
import com.koalamacrobar.explore.DriveAuthManager
import com.koalamacrobar.explore.DriveFolder
import com.koalamacrobar.explore.ExploreConstants
import com.koalamacrobar.explore.ExploreForegroundService
import com.koalamacrobar.explore.ExploreJsonCodec
import com.koalamacrobar.explore.ExploreLogStore
import com.koalamacrobar.explore.ExplorePreferences
import com.koalamacrobar.explore.ExploreSessionManager
import com.koalamacrobar.explore.ExploreState
import com.koalamacrobar.explore.GoogleDriveBridgeClient
import com.koalamacrobar.overlay.FloatingOverlayService
import com.koalamacrobar.service.MacroAccessibilityService
import com.koalamacrobar.service.MacroExecutionBridge
import com.koalamacrobar.update.ApkDownloadOutcome
import com.koalamacrobar.update.ApkInstaller
import com.koalamacrobar.update.GitHubAppUpdater
import com.koalamacrobar.update.UpdateCheckOutcome
import com.koalamacrobar.update.UpdateReleaseParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repository: MacroRepository
    private lateinit var explorePrefs: ExplorePreferences
    private lateinit var driveAuthManager: DriveAuthManager
    private lateinit var driveClient: GoogleDriveBridgeClient
    private lateinit var appUpdater: GitHubAppUpdater

    private lateinit var overlayStatusText: TextView
    private lateinit var a11yStatusText: TextView
    private lateinit var batteryStatusText: TextView
    private lateinit var notifStatusText: TextView
    private lateinit var toggleOverlayButton: Button
    private lateinit var toggleExploreButton: Button
    private lateinit var installedVersionText: TextView
    private lateinit var updateStatusText: TextView
    private lateinit var updateProgressBar: ProgressBar
    private lateinit var checkUpdateButton: Button
    private lateinit var driveAccountStatusText: TextView
    private lateinit var driveSignInOutButton: Button
    private lateinit var driveReadOnlyCheckBox: CheckBox
    private lateinit var driveFolderStatusText: TextView
    private lateinit var exploreStatusText: TextView
    private lateinit var exploreLogPathText: TextView
    private lateinit var jsonPathText: TextView
    private lateinit var jsonEditor: EditText

    private var flowJob: Job? = null
    private var updateJob: Job? = null
    private var pendingInstallApk: File? = null
    private var pendingInstallTag: String? = null

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissionStatuses()
    }

    private val googleSignInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val parsed = driveAuthManager.parseSignInResult(result.data)
        parsed.onSuccess { account ->
            Toast.makeText(
                this,
                "Signed in as ${account.email ?: "Google account"}",
                Toast.LENGTH_SHORT
            ).show()
            refreshExploreSetupUi()
        }.onFailure { error ->
            Toast.makeText(
                this,
                error.message ?: "Google Sign-In cancelled or failed.",
                Toast.LENGTH_LONG
            ).show()
            refreshExploreSetupUi()
        }
    }

    private val driveConsentRecoveryLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshExploreSetupUi()
    }

    private val unknownSourcesSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = pendingInstallApk
        val tag = pendingInstallTag
        if (apk != null && apk.exists()) {
            if (ApkInstaller.canInstallPackages(this)) {
                pendingInstallApk = null
                pendingInstallTag = null
                launchApkInstaller(apk, tag)
            } else {
                val msg = "Install unknown apps permission not granted. Enable it and tap UPDATE again."
                updateStatusText.text = msg
                updateStatusText.setTextColor(0xFFFBBF24.toInt())
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repository = MacroRepository.getInstance(this)
        explorePrefs = ExplorePreferences(this)
        driveAuthManager = DriveAuthManager(this, explorePrefs)
        driveClient = GoogleDriveBridgeClient(tokenProvider = driveAuthManager)
        appUpdater = GitHubAppUpdater()

        overlayStatusText = findViewById(R.id.tvOverlayStatus)
        a11yStatusText = findViewById(R.id.tvA11yStatus)
        batteryStatusText = findViewById(R.id.tvBatteryStatus)
        notifStatusText = findViewById(R.id.tvNotifStatus)
        toggleOverlayButton = findViewById(R.id.btnToggleOverlay)
        toggleExploreButton = findViewById(R.id.btnToggleExplore)
        installedVersionText = findViewById(R.id.tvInstalledVersion)
        updateStatusText = findViewById(R.id.tvUpdateStatus)
        updateProgressBar = findViewById(R.id.pbUpdateProgress)
        checkUpdateButton = findViewById(R.id.btnCheckUpdate)
        driveAccountStatusText = findViewById(R.id.tvDriveAccountStatus)
        driveSignInOutButton = findViewById(R.id.btnDriveSignInOut)
        driveReadOnlyCheckBox = findViewById(R.id.cbDriveReadOnlyScope)
        driveFolderStatusText = findViewById(R.id.tvDriveFolderStatus)
        exploreStatusText = findViewById(R.id.tvExploreStatus)
        exploreLogPathText = findViewById(R.id.tvExploreLogPath)
        jsonPathText = findViewById(R.id.tvJsonPath)
        jsonEditor = findViewById(R.id.etMacrosJson)

        val versionLabel = UpdateReleaseParser.formatInstalledVersion(
            versionName = BuildConfig.VERSION_NAME,
            buildNumber = BuildConfig.BUILD_NUMBER,
            commitSha = BuildConfig.COMMIT_SHA
        )
        installedVersionText.text = "Installed: $versionLabel"

        jsonPathText.text = repository.getFilePath()
        exploreLogPathText.text = "Local log: ${ExploreLogStore(filesDir).logFile.absolutePath}"
        driveReadOnlyCheckBox.isChecked = explorePrefs.includeReadOnlyScope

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

        toggleExploreButton.setOnClickListener {
            if (ExploreSessionManager.isRunning.value) {
                ExploreForegroundService.stop(this)
            } else {
                confirmAndStartExplore()
            }
        }

        checkUpdateButton.setOnClickListener {
            startManualUpdateCheck()
        }

        driveSignInOutButton.setOnClickListener {
            handleDriveSignInOut()
        }

        driveReadOnlyCheckBox.setOnCheckedChangeListener { _, isChecked ->
            explorePrefs.includeReadOnlyScope = isChecked
            refreshExploreSetupUi()
            if (driveAuthManager.getLastSignedInAccount() != null &&
                !driveAuthManager.isSignedInWithRequiredScopes()
            ) {
                Toast.makeText(
                    this,
                    "Tap Sign In to authorize the updated Drive scope.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        findViewById<Button>(R.id.btnPickOrCreateFolder).setOnClickListener {
            openDriveFolderPicker()
        }

        findViewById<Button>(R.id.btnSetFolderId).setOnClickListener {
            openManualFolderIdDialog()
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
        refreshExploreSetupUi()
        jsonEditor.setText(repository.readRawJson())
    }

    override fun onDestroy() {
        updateJob?.cancel()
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
                ExploreSessionManager.state.collectLatest { state ->
                    renderExploreState(state)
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

    private fun renderExploreState(state: ExploreState) {
        when (state) {
            is ExploreState.Running -> {
                toggleExploreButton.text = getString(R.string.btn_stop_explore)
                toggleExploreButton.setBackgroundResource(R.drawable.bg_stop_btn_active)
                val detail = state.detail ?: state.phase
                exploreStatusText.text =
                    "Exploring — step ${state.step} (${state.sessionId}): $detail"
                exploreStatusText.setTextColor(0xFF34D399.toInt())
            }
            is ExploreState.Ended -> {
                toggleExploreButton.text = getString(R.string.btn_start_explore)
                toggleExploreButton.setBackgroundResource(R.drawable.bg_explore_btn)
                exploreStatusText.text =
                    "Last session (${state.totalSteps} steps): ${state.reason}"
                exploreStatusText.setTextColor(
                    if (state.isError) 0xFFFBBF24.toInt() else 0xFFCBD5E1.toInt()
                )
            }
            is ExploreState.Idle -> {
                toggleExploreButton.text = getString(R.string.btn_start_explore)
                toggleExploreButton.setBackgroundResource(R.drawable.bg_explore_btn)
                val savedSummary = explorePrefs.lastSessionSummary
                exploreStatusText.text = if (savedSummary != null) {
                    "Last session: $savedSummary"
                } else {
                    "Explore status: Idle"
                }
                exploreStatusText.setTextColor(0xFFCBD5E1.toInt())
            }
        }
    }

    private fun confirmAndStartExplore() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Please enable 'Display over other apps' first.",
                Toast.LENGTH_LONG
            ).show()
            openOverlaySettings()
            return
        }
        if (!MacroExecutionBridge.isConnected()) {
            Toast.makeText(
                this,
                "Enable Koala Macro Bar Runner in Accessibility Settings first.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (!driveAuthManager.isSignedInWithRequiredScopes()) {
            Toast.makeText(
                this,
                "Sign in to Google Drive first.",
                Toast.LENGTH_LONG
            ).show()
            googleSignInLauncher.launch(driveAuthManager.getSignInIntent())
            return
        }
        if (explorePrefs.bridgeFolderId.isNullOrBlank()) {
            Toast.makeText(
                this,
                "Pick or create the 'Agent Bridge' folder first.",
                Toast.LENGTH_LONG
            ).show()
            openDriveFolderPicker()
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        AlertDialog.Builder(this)
            .setTitle("Start Explore Mode?")
            .setMessage(
                "Run Explore Mode ONLY in a test project of the target app (such as Koala Sampler), " +
                    "never on real work.\n\n" +
                    "Folder: ${explorePrefs.bridgeFolderName}\n" +
                    "Caps: 200 steps max, 4 hours max, 30 min poll timeout.\n" +
                    "Tap STOP on the banner or floating bar at any time to end instantly."
            )
            .setPositiveButton("Start Explore") { _, _ ->
                if (!FloatingOverlayService.isRunning.value) {
                    FloatingOverlayService.start(this)
                }
                ExploreForegroundService.start(this)
                Toast.makeText(
                    this,
                    "Explore Mode started — switch to your test project.",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun handleDriveSignInOut() {
        val signedIn = driveAuthManager.isSignedInWithRequiredScopes()
        if (signedIn) {
            uiScope.launch {
                driveAuthManager.signOut()
                Toast.makeText(this@MainActivity, "Signed out of Google Drive", Toast.LENGTH_SHORT)
                    .show()
                refreshExploreSetupUi()
            }
        } else {
            googleSignInLauncher.launch(driveAuthManager.getSignInIntent())
        }
    }

    private fun openDriveFolderPicker() {
        if (!driveAuthManager.isSignedInWithRequiredScopes()) {
            Toast.makeText(this, "Sign in to Google Drive first.", Toast.LENGTH_SHORT).show()
            googleSignInLauncher.launch(driveAuthManager.getSignInIntent())
            return
        }

        Toast.makeText(this, "Loading Google Drive folders...", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            val result = runCatching { driveClient.listFolders(limit = 50) }
            result.onSuccess { folders ->
                showFolderSelectionDialog(folders)
            }.onFailure { error ->
                if (error is DriveAuthException && error.recoveryIntent != null) {
                    driveConsentRecoveryLauncher.launch(error.recoveryIntent)
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Could not list Drive folders: ${error.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showFolderSelectionDialog(folders: List<DriveFolder>) {
        // Put any exact "Agent Bridge" match at the top for quick selection.
        val sorted = folders.sortedWith(
            compareByDescending<DriveFolder> {
                it.name.equals(ExploreConstants.DEFAULT_BRIDGE_FOLDER_NAME, ignoreCase = true)
            }.thenBy { it.name.lowercase() }
        )

        val labels = ArrayList<String>(sorted.size + 1)
        labels.add("+ Create \"${ExploreConstants.DEFAULT_BRIDGE_FOLDER_NAME}\" folder in My Drive")
        for (folder in sorted) {
            labels.add("${folder.name}  (${folder.id.take(10)}...)")
        }

        AlertDialog.Builder(this)
            .setTitle("Select Agent Bridge Folder")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) {
                    createDefaultBridgeFolder()
                } else {
                    val chosen = sorted[which - 1]
                    explorePrefs.saveBridgeFolder(chosen)
                    refreshExploreSetupUi()
                    Toast.makeText(
                        this,
                        "Selected '${chosen.name}'",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createDefaultBridgeFolder() {
        uiScope.launch {
            val result = runCatching {
                driveClient.findOrCreateFolder(
                    name = ExploreConstants.DEFAULT_BRIDGE_FOLDER_NAME,
                    parentId = null
                )
            }
            result.onSuccess { folder ->
                explorePrefs.saveBridgeFolder(folder)
                refreshExploreSetupUi()
                Toast.makeText(
                    this@MainActivity,
                    "Using '${folder.name}' (${folder.id.take(10)}...)",
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { error ->
                if (error is DriveAuthException && error.recoveryIntent != null) {
                    driveConsentRecoveryLauncher.launch(error.recoveryIntent)
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Failed to create folder: ${error.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun openManualFolderIdDialog() {
        val input = EditText(this).apply {
            hint = "Folder ID or drive.google.com/drive/folders/..."
            setText(explorePrefs.bridgeFolderId.orEmpty())
            setSingleLine(true)
        }

        AlertDialog.Builder(this)
            .setTitle("Set Agent Bridge Folder ID")
            .setMessage("Paste a Google Drive folder ID or folder URL.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val folderId = ExploreJsonCodec.extractFolderId(input.text.toString())
                if (folderId.isBlank()) {
                    Toast.makeText(this, "Enter a valid Drive folder ID.", Toast.LENGTH_SHORT)
                        .show()
                    return@setPositiveButton
                }
                verifyAndSaveFolderId(folderId)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun verifyAndSaveFolderId(folderId: String) {
        if (!driveAuthManager.isSignedInWithRequiredScopes()) {
            explorePrefs.saveBridgeFolder(
                DriveFolder(id = folderId, name = ExploreConstants.DEFAULT_BRIDGE_FOLDER_NAME)
            )
            refreshExploreSetupUi()
            Toast.makeText(this, "Saved folder ID (sign in to verify).", Toast.LENGTH_SHORT).show()
            return
        }

        uiScope.launch {
            val result = runCatching { driveClient.getFolder(folderId) }
            result.onSuccess { folder ->
                explorePrefs.saveBridgeFolder(folder)
                refreshExploreSetupUi()
                Toast.makeText(
                    this@MainActivity,
                    "Verified '${folder.name}'",
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { error ->
                // Save anyway if user is using strict drive.file scope on an externally created ID,
                // while surfacing the Drive response clearly.
                explorePrefs.saveBridgeFolder(
                    DriveFolder(id = folderId, name = ExploreConstants.DEFAULT_BRIDGE_FOLDER_NAME)
                )
                refreshExploreSetupUi()
                Toast.makeText(
                    this@MainActivity,
                    "Saved ID (verify returned: ${error.message})",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun refreshExploreSetupUi() {
        val signedIn = driveAuthManager.isSignedInWithRequiredScopes()
        val email = driveAuthManager.getSignedInEmail()
        if (signedIn) {
            setStatusBadge(
                driveAccountStatusText,
                true,
                email ?: "Signed in",
                "Not signed in"
            )
            driveSignInOutButton.text = "Sign Out"
        } else {
            val statusLabel = if (email != null) {
                "$email (re-authorize scope)"
            } else {
                "Not signed in"
            }
            setStatusBadge(driveAccountStatusText, false, "", statusLabel)
            driveSignInOutButton.text = "Sign In"
        }

        val folderId = explorePrefs.bridgeFolderId
        if (folderId != null) {
            driveFolderStatusText.text = "${explorePrefs.bridgeFolderName} ($folderId)"
            driveFolderStatusText.setTextColor(0xFF34D399.toInt())
        } else {
            driveFolderStatusText.text = "Not selected — pick or create 'Agent Bridge'"
            driveFolderStatusText.setTextColor(0xFFFBBF24.toInt())
        }

        renderExploreState(ExploreSessionManager.state.value)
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

    private fun startManualUpdateCheck() {
        if (updateJob?.isActive == true) return

        pendingInstallApk = null
        pendingInstallTag = null

        if (!ApkInstaller.hasNetworkConnectivity(this)) {
            val msg = "No network connection."
            updateStatusText.text = msg
            updateStatusText.setTextColor(0xFFFBBF24.toInt())
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            return
        }

        updateJob = uiScope.launch {
            checkUpdateButton.isEnabled = false
            checkUpdateButton.text = getString(R.string.btn_update_checking)
            updateProgressBar.visibility = View.VISIBLE
            updateProgressBar.isIndeterminate = true
            updateStatusText.text = "Checking GitHub Releases..."
            updateStatusText.setTextColor(0xFFCBD5E1.toInt())

            try {
                when (val checkResult = appUpdater.checkLatestRelease()) {
                    is UpdateCheckOutcome.AlreadyUpToDate -> {
                        updateStatusText.text =
                            "Up to date (latest: ${checkResult.latestRelease.tagName})"
                        updateStatusText.setTextColor(0xFF34D399.toInt())
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_already_latest),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    is UpdateCheckOutcome.Failure -> {
                        updateStatusText.text = checkResult.userMessage
                        updateStatusText.setTextColor(0xFFFBBF24.toInt())
                        Toast.makeText(
                            this@MainActivity,
                            checkResult.userMessage,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is UpdateCheckOutcome.UpdateAvailable -> {
                        val release = checkResult.release
                        checkUpdateButton.text = getString(R.string.btn_update_downloading)
                        updateStatusText.text = "Downloading ${release.tagName}..."
                        updateStatusText.setTextColor(0xFF38BDF8.toInt())

                        val downloadResult = appUpdater.downloadApk(
                            release = release,
                            updatesDir = ApkInstaller.getUpdatesDir(this@MainActivity)
                        ) { progress ->
                            runOnUiThread {
                                if (isDestroyed || isFinishing) return@runOnUiThread
                                val pct = progress.percent
                                if (pct != null) {
                                    updateProgressBar.isIndeterminate = false
                                    updateProgressBar.progress = pct
                                    val downloaded = ApkInstaller.formatBytes(progress.bytesDownloaded)
                                    val total = ApkInstaller.formatBytes(
                                        progress.totalBytes ?: progress.bytesDownloaded
                                    )
                                    updateStatusText.text =
                                        "Downloading ${release.tagName}... $pct% ($downloaded / $total)"
                                } else {
                                    updateProgressBar.isIndeterminate = true
                                    val downloaded = ApkInstaller.formatBytes(progress.bytesDownloaded)
                                    updateStatusText.text =
                                        "Downloading ${release.tagName}... $downloaded"
                                }
                            }
                        }

                        when (downloadResult) {
                            is ApkDownloadOutcome.Failure -> {
                                updateStatusText.text = downloadResult.userMessage
                                updateStatusText.setTextColor(0xFFFBBF24.toInt())
                                Toast.makeText(
                                    this@MainActivity,
                                    downloadResult.userMessage,
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            is ApkDownloadOutcome.Success -> {
                                val apkFile = downloadResult.apkFile
                                if (!ApkInstaller.canInstallPackages(this@MainActivity)) {
                                    pendingInstallApk = apkFile
                                    pendingInstallTag = release.tagName
                                    val msg =
                                        "Allow 'Install unknown apps' for Koala Macro Bar to install ${release.tagName}."
                                    updateStatusText.text = msg
                                    updateStatusText.setTextColor(0xFFFBBF24.toInt())
                                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                                    runCatching {
                                        unknownSourcesSettingsLauncher.launch(
                                            ApkInstaller.createUnknownSourcesSettingsIntent(this@MainActivity)
                                        )
                                    }.onFailure {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Open Settings -> Apps -> Koala Macro Bar -> Install unknown apps.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                } else {
                                    launchApkInstaller(apkFile, release.tagName)
                                }
                            }
                        }
                    }
                }
            } finally {
                checkUpdateButton.isEnabled = true
                checkUpdateButton.text = getString(R.string.btn_update)
                updateProgressBar.visibility = View.GONE
                updateProgressBar.isIndeterminate = false
                updateProgressBar.progress = 0
            }
        }
    }

    private fun launchApkInstaller(apkFile: File, releaseTag: String?) {
        val label = releaseTag ?: apkFile.name
        ApkInstaller.launchInstaller(this, apkFile).onSuccess {
            updateStatusText.text = "Downloaded $label — tap Install on the Android prompt."
            updateStatusText.setTextColor(0xFF34D399.toInt())
        }.onFailure { error ->
            val msg = "Could not open package installer: ${error.message ?: "unknown error"}"
            updateStatusText.text = msg
            updateStatusText.setTextColor(0xFFFBBF24.toInt())
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }
}

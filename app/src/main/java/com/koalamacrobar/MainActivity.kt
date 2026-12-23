package com.koalamacrobar

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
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
import com.koalamacrobar.explore.DriveRetryPolicy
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
import com.koalamacrobar.sync.DriveKoalaSongSource
import com.koalamacrobar.sync.KoalaGrant
import com.koalamacrobar.sync.KoalaSongSyncer
import com.koalamacrobar.sync.KoalaSyncConstants
import com.koalamacrobar.sync.KoalaSyncFormatter
import com.koalamacrobar.sync.KoalaSyncOperationController
import com.koalamacrobar.sync.KoalaSyncPreferences
import com.koalamacrobar.sync.KoalaTreeResolver
import com.koalamacrobar.sync.KoalaWriteProbe
import com.koalamacrobar.sync.ProbeVerdict
import com.koalamacrobar.sync.SafKoalaSongsFolder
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
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repository: MacroRepository
    private lateinit var explorePrefs: ExplorePreferences
    private lateinit var driveAuthManager: DriveAuthManager
    private lateinit var driveClient: GoogleDriveBridgeClient
    private lateinit var koalaSyncDriveClient: GoogleDriveBridgeClient
    private lateinit var appUpdater: GitHubAppUpdater
    private lateinit var koalaSyncPrefs: KoalaSyncPreferences

    private lateinit var overlayStatusText: TextView
    private lateinit var a11yStatusText: TextView
    private lateinit var batteryStatusText: TextView
    private lateinit var notifStatusText: TextView
    private lateinit var micStatusText: TextView
    private lateinit var toggleOverlayButton: Button
    private lateinit var toggleExploreButton: Button
    private lateinit var installedVersionText: TextView
    private lateinit var updateStatusText: TextView
    private lateinit var updateProgressBar: ProgressBar
    private lateinit var checkUpdateButton: Button
    private lateinit var koalaGrantButton: Button
    private lateinit var koalaResetGrantButton: Button
    private lateinit var koalaGrantInfoText: TextView
    private lateinit var koalaTestWriteButton: Button
    private lateinit var koalaSyncNowButton: Button
    private lateinit var koalaSyncGateReasonText: TextView
    private lateinit var koalaProbeResultText: TextView
    private lateinit var koalaSyncSummaryText: TextView
    private lateinit var koalaSyncLogText: TextView
    private lateinit var koalaClearLogButton: Button
    private lateinit var driveAccountStatusText: TextView
    private lateinit var driveSignInOutButton: Button
    private lateinit var driveReadOnlyCheckBox: CheckBox
    private lateinit var legacyAskCheckBox: CheckBox
    private lateinit var driveFolderStatusText: TextView
    private lateinit var exploreStatusText: TextView
    private lateinit var voiceAskStatusText: TextView
    private lateinit var exploreLogPathText: TextView
    private lateinit var jsonPathText: TextView
    private lateinit var jsonEditor: EditText

    private var flowJob: Job? = null
    private var updateJob: Job? = null
    private val koalaSyncController = KoalaSyncOperationController()
    private var pendingInstallApk: File? = null
    private var pendingInstallTag: String? = null
    private var pendingReturnToOverlayAfterMic: Boolean = false

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissionStatuses()
    }

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissionStatuses()
        val returnToOverlay = pendingReturnToOverlayAfterMic
        pendingReturnToOverlayAfterMic = false
        if (granted) {
            if (returnToOverlay) {
                FloatingOverlayService.startVoiceAsk(this)
                moveTaskToBack(true)
            } else {
                Toast.makeText(
                    this,
                    "Microphone permission granted for overlay Voice ASK.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            val permanentlyDenied = !shouldShowRequestPermissionRationale(
                Manifest.permission.RECORD_AUDIO
            )
            if (returnToOverlay) {
                FloatingOverlayService.notifyVoiceAskMicDenied(this, permanentlyDenied)
            }
            if (permanentlyDenied) {
                AlertDialog.Builder(this)
                    .setTitle("Microphone Permission Required")
                    .setMessage(
                        "Microphone access was denied. Enable Microphone in Android App Settings " +
                            "to record voice prompts for Mark without leaving Koala."
                    )
                    .setPositiveButton("App Settings") { _, _ ->
                        openAppSettings()
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        if (returnToOverlay) {
                            moveTaskToBack(true)
                        }
                    }
                    .show()
            } else if (returnToOverlay) {
                moveTaskToBack(true)
            } else {
                Toast.makeText(
                    this,
                    "Microphone permission denied.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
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

    private val koalaFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val treeUri = data?.data
            if (treeUri != null) {
                handleKoalaFolderGranted(treeUri, data.flags)
            }
        }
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
        pendingReturnToOverlayAfterMic =
            savedInstanceState?.getBoolean(STATE_RETURN_TO_OVERLAY_AFTER_MIC, false) ?: false

        repository = MacroRepository.getInstance(this)
        explorePrefs = ExplorePreferences(this)
        driveAuthManager = DriveAuthManager(this, explorePrefs)
        driveClient = GoogleDriveBridgeClient(tokenProvider = driveAuthManager)
        koalaSyncDriveClient = GoogleDriveBridgeClient(
            tokenProvider = driveAuthManager,
            retryPolicy = DriveRetryPolicy(
                maxAttempts = 2,
                initialBackoffMs = 1_000L,
                maxBackoffMs = 2_000L,
                jitterRatio = 0.0
            ),
            httpClient = GoogleDriveBridgeClient.defaultHttpClient().newBuilder()
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
        )
        appUpdater = GitHubAppUpdater()
        koalaSyncPrefs = KoalaSyncPreferences(this)

        overlayStatusText = findViewById(R.id.tvOverlayStatus)
        a11yStatusText = findViewById(R.id.tvA11yStatus)
        batteryStatusText = findViewById(R.id.tvBatteryStatus)
        notifStatusText = findViewById(R.id.tvNotifStatus)
        micStatusText = findViewById(R.id.tvMicStatus)
        toggleOverlayButton = findViewById(R.id.btnToggleOverlay)
        toggleExploreButton = findViewById(R.id.btnToggleExplore)
        installedVersionText = findViewById(R.id.tvInstalledVersion)
        updateStatusText = findViewById(R.id.tvUpdateStatus)
        updateProgressBar = findViewById(R.id.pbUpdateProgress)
        checkUpdateButton = findViewById(R.id.btnCheckUpdate)
        koalaGrantButton = findViewById(R.id.btnKoalaGrant)
        koalaResetGrantButton = findViewById(R.id.btnKoalaResetGrant)
        koalaGrantInfoText = findViewById(R.id.tvKoalaGrantInfo)
        koalaTestWriteButton = findViewById(R.id.btnKoalaTestWrite)
        koalaSyncNowButton = findViewById(R.id.btnKoalaSyncNow)
        koalaSyncGateReasonText = findViewById(R.id.tvKoalaSyncGateReason)
        koalaProbeResultText = findViewById(R.id.tvKoalaProbeResult)
        koalaSyncSummaryText = findViewById(R.id.tvKoalaSyncSummary)
        koalaSyncLogText = findViewById(R.id.tvKoalaSyncLog)
        koalaClearLogButton = findViewById(R.id.btnKoalaClearLog)
        driveAccountStatusText = findViewById(R.id.tvDriveAccountStatus)
        driveSignInOutButton = findViewById(R.id.btnDriveSignInOut)
        driveReadOnlyCheckBox = findViewById(R.id.cbDriveReadOnlyScope)
        legacyAskCheckBox = findViewById(R.id.cbLegacyAskMuse)
        driveFolderStatusText = findViewById(R.id.tvDriveFolderStatus)
        exploreStatusText = findViewById(R.id.tvExploreStatus)
        voiceAskStatusText = findViewById(R.id.tvVoiceAskStatus)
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
        legacyAskCheckBox.isChecked = explorePrefs.legacyAskOpensMuse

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

        findViewById<Button>(R.id.btnGrantMic).setOnClickListener {
            promptMicPermissionFromDashboard()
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

        koalaGrantButton.setOnClickListener {
            launchKoalaFolderPicker()
        }

        koalaResetGrantButton.setOnClickListener {
            handleKoalaResetGrant()
        }

        koalaTestWriteButton.setOnClickListener {
            startKoalaWriteProbe()
        }

        koalaSyncNowButton.setOnClickListener {
            startKoalaSongSync()
        }

        koalaClearLogButton.setOnClickListener {
            koalaSyncPrefs.clearLog()
            refreshKoalaSyncUi()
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

        legacyAskCheckBox.setOnCheckedChangeListener { _, isChecked ->
            explorePrefs.legacyAskOpensMuse = isChecked
            Toast.makeText(
                this,
                if (isChecked) {
                    "ASK set to legacy mode (switches to Muse)."
                } else {
                    "ASK set to overlay voice recording (never leaves Koala)."
                },
                Toast.LENGTH_SHORT
            ).show()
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
        handleIncomingIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_RETURN_TO_OVERLAY_AFTER_MIC, pendingReturnToOverlayAfterMic)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatuses()
        refreshExploreSetupUi()
        jsonEditor.setText(repository.readRawJson())
    }

    override fun onDestroy() {
        koalaSyncController.cancel()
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
        val voiceAskSummary = explorePrefs.lastVoiceAskSummary
        if (voiceAskSummary != null) {
            voiceAskStatusText.visibility = View.VISIBLE
            voiceAskStatusText.text = "Last Voice ASK: $voiceAskSummary"
        } else {
            voiceAskStatusText.visibility = View.GONE
        }
        refreshKoalaSyncUi()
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

        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        setStatusBadge(micStatusText, micGranted, "Granted", "Required for ASK")
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming?.getBooleanExtra(EXTRA_REQUEST_MIC_PERMISSION, false) != true) return
        incoming.removeExtra(EXTRA_REQUEST_MIC_PERMISSION)
        val returnToOverlay = incoming.getBooleanExtra(EXTRA_RETURN_TO_OVERLAY, false)
        incoming.removeExtra(EXTRA_RETURN_TO_OVERLAY)

        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            if (returnToOverlay) {
                FloatingOverlayService.startVoiceAsk(this)
                moveTaskToBack(true)
            }
            return
        }

        pendingReturnToOverlayAfterMic = returnToOverlay
        requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun promptMicPermissionFromDashboard() {
        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            Toast.makeText(this, "Microphone permission is already granted.", Toast.LENGTH_SHORT)
                .show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Allow Microphone Access?")
            .setMessage(
                "Koala Macro Bar uses your microphone only when you tap ASK to record a voice " +
                    "prompt for Mark directly in the floating overlay — without leaving Koala."
            )
            .setPositiveButton("Allow") { _, _ ->
                pendingReturnToOverlayAfterMic = false
                requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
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

    // ---- Koala Sync --------------------------------------------------------------------

    private fun launchKoalaFolderPicker() {
        if (koalaSyncController.isBusy) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        runCatching {
            koalaFolderPickerLauncher.launch(intent)
        }.onFailure { error ->
            val msg = "Could not open folder picker: ${formatKoalaError(error)}"
            appendKoalaLogLive("Grant failed: $msg")
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            refreshKoalaSyncUi()
        }
    }

    private fun handleKoalaFolderGranted(treeUri: Uri, intentFlags: Int) {
        if (koalaSyncController.isBusy) return

        val previousGrant = koalaSyncPrefs.loadGrant()
        if (previousGrant != null && previousGrant.treeUri != treeUri.toString()) {
            releasePersistedPermission(Uri.parse(previousGrant.treeUri))
        }

        val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        var permissionNote: String? = null
        try {
            contentResolver.takePersistableUriPermission(treeUri, rwFlags)
        } catch (rwError: SecurityException) {
            val offeredFlags = intentFlags and rwFlags
            val fallbackTaken = if (offeredFlags != 0) {
                runCatching {
                    contentResolver.takePersistableUriPermission(treeUri, offeredFlags)
                }.isSuccess
            } else {
                false
            }
            permissionNote = if (fallbackTaken) {
                "Persistable read+write refused (${rwError.message ?: rwError::class.java.simpleName}); " +
                    "took offered flags only (0x${Integer.toHexString(offeredFlags)})."
            } else {
                "takePersistableUriPermission failed: ${formatKoalaError(rwError)}"
            }
        } catch (t: Throwable) {
            permissionNote = "takePersistableUriPermission failed: ${formatKoalaError(t)}"
        }

        appendKoalaLogLive("Grant selected: inspecting $treeUri…")
        koalaSyncController.launch(
            scope = uiScope,
            label = "Inspecting granted folder…",
            onStateChanged = { refreshKoalaSyncUi() },
            onError = { error ->
                appendKoalaLogLive("Grant failed: ${formatKoalaError(error)}")
            }
        ) {
            val resolved = withContext(Dispatchers.IO) {
                KoalaTreeResolver.resolve(this@MainActivity, treeUri)
            }
            val combinedDetail = listOfNotNull(
                permissionNote,
                resolved.detail?.takeIf { it.isNotBlank() }
            ).joinToString("\n").ifBlank { null }

            val grant = resolved.copy(detail = combinedDetail)
            koalaSyncPrefs.saveGrant(grant)

            val songsSummary = if (grant.songsDocumentId != null) {
                "songs found (id=${grant.songsDocumentId})"
            } else {
                "songs NOT found"
            }
            appendKoalaLogLive(
                "Granted '${grant.treeName ?: "<unnamed>"}' authority=${grant.authority ?: "<none>"}; $songsSummary"
            )
            if (permissionNote != null) {
                appendKoalaLogLive("Grant note: $permissionNote")
            }
        }
    }

    private fun handleKoalaResetGrant() {
        if (koalaSyncController.isBusy) return
        val existing = koalaSyncPrefs.loadGrant()
        if (existing != null) {
            releasePersistedPermission(Uri.parse(existing.treeUri))
        }
        koalaSyncPrefs.clearGrantAndState()
        appendKoalaLogLive("Reset grant: released persisted URI permission and cleared stored state.")
        Toast.makeText(this, "Koala folder grant reset.", Toast.LENGTH_SHORT).show()
        refreshKoalaSyncUi()
    }

    private fun startKoalaWriteProbe() {
        if (koalaSyncController.isBusy) return
        val grant = koalaSyncPrefs.loadGrant()
        val songsId = grant?.songsDocumentId
        val folderKey = grant?.folderKey
        if (grant == null || songsId == null || folderKey == null) {
            refreshKoalaSyncUi()
            return
        }
        val treeUri = Uri.parse(grant.treeUri)
        if (findPersistedPermission(treeUri) == null) {
            appendKoalaLogLive("Write probe skipped: persisted URI permission was lost.")
            refreshKoalaSyncUi()
            return
        }

        appendKoalaLogLive("Write probe started in '${grant.songsName ?: KoalaSyncConstants.SONGS_FOLDER_NAME}' ($songsId)")
        koalaTestWriteButton.text = getString(R.string.btn_koala_testing)
        koalaSyncController.launch(
            scope = uiScope,
            label = "Running write probe…",
            onStateChanged = { refreshKoalaSyncUi() },
            onError = { error ->
                val detail = formatKoalaError(error)
                appendKoalaLogLive("Write probe failed: $detail")
            },
            onFinally = {
                koalaTestWriteButton.text = getString(R.string.btn_koala_test_write)
            }
        ) {
            val report = withContext(Dispatchers.IO) {
                val folder = SafKoalaSongsFolder(this@MainActivity, treeUri, songsId)
                KoalaWriteProbe(
                    folder = folder,
                    flagFormatter = SafKoalaSongsFolder::formatDocumentFlags
                ).run()
            }
            koalaSyncPrefs.saveProbe(folderKey, report, System.currentTimeMillis())
            appendKoalaLogLive("Write probe verdict: ${report.verdict.name} — ${report.summary}")
            report.steps.filterNot { it.ok }.forEach { failed ->
                appendKoalaLogLive("  FAIL ${failed.name}: ${failed.detail}")
            }
        }
    }

    private fun startKoalaSongSync() {
        if (koalaSyncController.isBusy) return
        val grant = koalaSyncPrefs.loadGrant()
        val songsId = grant?.songsDocumentId
        val folderKey = grant?.folderKey
        if (grant == null || songsId == null || folderKey == null) {
            refreshKoalaSyncUi()
            return
        }
        val probePassed = koalaSyncPrefs.probeFolderKey() == folderKey &&
            koalaSyncPrefs.probeVerdict() == ProbeVerdict.PASSED
        if (!probePassed) {
            Toast.makeText(this, "Run 'Test write' and confirm it passes before syncing.", Toast.LENGTH_LONG).show()
            refreshKoalaSyncUi()
            return
        }
        val treeUri = Uri.parse(grant.treeUri)
        if (findPersistedPermission(treeUri) == null) {
            recordSyncFailure("Persisted URI permission was lost. Tap 'Grant Koala folder' again.")
            refreshKoalaSyncUi()
            return
        }
        if (!driveAuthManager.isSignedInWithRequiredScopes()) {
            val msg = "Not signed in to Google Drive. Sign in under Explore Mode below first."
            recordSyncFailure(msg)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            refreshKoalaSyncUi()
            return
        }
        if (!explorePrefs.includeReadOnlyScope || !driveAuthManager.hasReadOnlyScope()) {
            val msg =
                "Missing 'drive.readonly' scope (required to read Mark's .koala files). " +
                    "Check 'Include drive.readonly' under Explore Mode below and tap Sign In."
            recordSyncFailure(msg)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            refreshKoalaSyncUi()
            return
        }

        // Log immediately on tap before any auth or network work begins.
        appendKoalaLogLive("Sync started (Drive folder ${KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID})")
        koalaSyncNowButton.text = getString(R.string.btn_koala_syncing)
        koalaSyncController.launch(
            scope = uiScope,
            label = "Syncing songs from Drive…",
            onStateChanged = { refreshKoalaSyncUi() },
            onError = { error ->
                recordSyncFailure(formatKoalaError(error))
            },
            onFinally = {
                koalaSyncNowButton.text = getString(R.string.btn_koala_sync_now)
            }
        ) {
            val (report, fatalCause) = withContext(Dispatchers.IO) {
                val folder = SafKoalaSongsFolder(this@MainActivity, treeUri, songsId)
                val source = DriveKoalaSongSource(
                    driveClient = koalaSyncDriveClient,
                    folderId = KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID,
                    tokenProvider = driveAuthManager
                )
                val syncer = KoalaSongSyncer(
                    folder = folder,
                    source = source,
                    store = koalaSyncPrefs,
                    folderKey = folderKey,
                    cacheDir = File(cacheDir, "koala_sync"),
                    log = { line -> appendKoalaLogLive(line) }
                )
                syncer.run() to syncer.lastFatalCause
            }

            val summary = KoalaSyncFormatter.formatReport(
                report = report,
                readOnlyScopeEnabled = explorePrefs.includeReadOnlyScope && driveAuthManager.hasReadOnlyScope()
            )
            koalaSyncPrefs.lastSyncAtMs = report.finishedAtMs
            koalaSyncPrefs.lastSyncSummary = summary

            if (fatalCause is DriveAuthException && fatalCause.recoveryIntent != null) {
                driveConsentRecoveryLauncher.launch(fatalCause.recoveryIntent)
            }
        }
    }

    private fun recordSyncFailure(message: String) {
        val now = System.currentTimeMillis()
        appendKoalaLogLive("Sync failed: $message")
        koalaSyncPrefs.lastSyncAtMs = now
        koalaSyncPrefs.lastSyncSummary =
            "Last sync: ${KoalaSyncFormatter.formatTimestamp(now)}\nSync failed: $message"
    }

    private fun appendKoalaLogLive(message: String) {
        koalaSyncPrefs.appendLog(message)
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            renderKoalaSyncLog()
        }
    }

    private fun renderKoalaSyncLog() {
        val lines = koalaSyncPrefs.logLines()
        koalaSyncLogText.text = if (lines.isEmpty()) "(empty)" else lines.takeLast(30).joinToString("\n")
    }

    private fun formatKoalaError(t: Throwable): String {
        val name = t::class.java.name
        val msg = t.message?.takeIf { it.isNotBlank() }
        return if (msg != null) "$name: $msg" else name
    }

    private fun refreshKoalaSyncUi() {
        val busy = koalaSyncController.isBusy
        val grant = koalaSyncPrefs.loadGrant()
        val persisted = grant?.let { findPersistedPermission(Uri.parse(it.treeUri)) }
        val driveSignedIn = driveAuthManager.isSignedInWithRequiredScopes()
        val hasReadOnlyScope = explorePrefs.includeReadOnlyScope && driveAuthManager.hasReadOnlyScope()
        val driveEmail = driveAuthManager.getSignedInEmail()

        // 1. Grant + Drive source details.
        koalaGrantInfoText.text = buildKoalaGrantInfoText(
            grant = grant,
            persisted = persisted,
            driveSignedIn = driveSignedIn,
            hasReadOnlyScope = hasReadOnlyScope,
            driveEmail = driveEmail
        )

        // 2. Write probe status (scoped to the currently granted folderKey).
        val probeMatchesGrant = grant?.folderKey != null && koalaSyncPrefs.probeFolderKey() == grant.folderKey
        val verdict = if (probeMatchesGrant) koalaSyncPrefs.probeVerdict() else null
        val probeText = if (probeMatchesGrant) koalaSyncPrefs.probeText() else null

        if (probeText != null && verdict != null) {
            val testedAt = KoalaSyncFormatter.formatTimestamp(koalaSyncPrefs.probeAtMs())
            koalaProbeResultText.text = "Tested: $testedAt\n$probeText"
            koalaProbeResultText.setTextColor(
                when (verdict) {
                    ProbeVerdict.PASSED -> 0xFF34D399.toInt()
                    ProbeVerdict.READ_ONLY -> 0xFFFCA5A5.toInt()
                    ProbeVerdict.FAILED -> 0xFFFBBF24.toInt()
                }
            )
        } else {
            koalaProbeResultText.text = "Not run yet."
            koalaProbeResultText.setTextColor(0xFF94A3B8.toInt())
        }

        // 3. Gate controls & explicit reason.
        val canTestWrite = !busy && grant != null && persisted != null && grant.songsDocumentId != null
        val probePassed = verdict == ProbeVerdict.PASSED
        val canSync = canTestWrite && probePassed && driveSignedIn && hasReadOnlyScope

        setButtonAvailability(koalaGrantButton, !busy)
        setButtonAvailability(koalaResetGrantButton, !busy && grant != null)
        setButtonAvailability(koalaTestWriteButton, canTestWrite)
        setButtonAvailability(koalaSyncNowButton, canSync)

        val (gateMessage, gateColor) = when {
            busy -> (koalaSyncController.busyLabel ?: "Working…") to 0xFF38BDF8.toInt()
            grant == null -> "Sync disabled: tap 'Grant Koala folder' and pick the Koala root." to 0xFFFBBF24.toInt()
            persisted == null -> "Sync disabled: persisted folder permission was lost. Tap 'Grant Koala folder' again." to 0xFFFCA5A5.toInt()
            grant.songsDocumentId == null -> "Sync disabled: no 'songs' folder found inside the granted tree." to 0xFFFCA5A5.toInt()
            verdict == null -> "Sync disabled: tap 'Test write' first to check if Koala's provider accepts writes." to 0xFFFBBF24.toInt()
            verdict == ProbeVerdict.READ_ONLY -> "Sync disabled: Koala's provider refused writes (read-only). See Write Probe below." to 0xFFFCA5A5.toInt()
            verdict == ProbeVerdict.FAILED -> "Sync disabled: write probe did not pass. See Write Probe below." to 0xFFFCA5A5.toInt()
            !driveSignedIn -> "Write probe passed. Sign in to Google Drive in the Explore Mode section below to enable Sync." to 0xFFFBBF24.toInt()
            !hasReadOnlyScope -> "Sync disabled: 'drive.readonly' scope is required to read Mark's .koala files. Check 'Include drive.readonly' under Explore Mode below and tap Sign In." to 0xFFFBBF24.toInt()
            else -> {
                val tracked = koalaSyncPrefs.recordCount(grant.folderKey)
                "Ready to sync ($tracked song${if (tracked == 1) "" else "s"} tracked by Macro Bar)." to 0xFF34D399.toInt()
            }
        }
        koalaSyncGateReasonText.text = gateMessage
        koalaSyncGateReasonText.setTextColor(gateColor)

        // 4. Sync summary & log.
        val savedSummary = koalaSyncPrefs.lastSyncSummary
        koalaSyncSummaryText.text = savedSummary ?: "Never synced."
        koalaSyncSummaryText.setTextColor(
            if (savedSummary != null) 0xFFE2E8F0.toInt() else 0xFF94A3B8.toInt()
        )

        renderKoalaSyncLog()
    }

    private fun buildKoalaGrantInfoText(
        grant: KoalaGrant?,
        persisted: android.content.UriPermission?,
        driveSignedIn: Boolean,
        hasReadOnlyScope: Boolean,
        driveEmail: String?
    ): String = buildString {
        if (grant == null) {
            append("Tree: (none granted)\n")
            append("Authority: —\n")
            append("Songs folder: —\n")
        } else {
            append("Tree: ").append(grant.treeName ?: "<unnamed>").append('\n')
            append("Authority: ").append(grant.authority ?: "<unknown>").append('\n')
            val permText = when {
                persisted == null -> "LOST (re-grant required)"
                persisted.isReadPermission && persisted.isWritePermission -> "persisted (read + write)"
                persisted.isReadPermission -> "persisted (read-only)"
                persisted.isWritePermission -> "persisted (write-only)"
                else -> "persisted (no flags)"
            }
            append("Permission: ").append(permText).append('\n')
            if (grant.songsDocumentId != null) {
                append("Songs folder: FOUND ('").append(grant.songsName ?: KoalaSyncConstants.SONGS_FOLDER_NAME)
                    .append("')\n")
                append("Songs docId: ").append(grant.songsDocumentId).append('\n')
                if (!grant.songsFlags.isNullOrBlank()) {
                    append("Songs flags: ").append(grant.songsFlags).append('\n')
                }
            } else {
                append("Songs folder: NOT FOUND\n")
            }
            if (!grant.detail.isNullOrBlank()) {
                append(grant.detail).append('\n')
            }
        }
        append("Drive source: Agent Bridge (").append(KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID).append(")\n")
        append("Drive auth: ")
        if (driveSignedIn && hasReadOnlyScope) {
            append("signed in as ").append(driveEmail ?: "Google account").append(" (drive.readonly OK)")
        } else if (driveSignedIn) {
            append(driveEmail ?: "signed in").append(" (MISSING drive.readonly — enable under Explore Mode below)")
        } else if (driveEmail != null) {
            append(driveEmail).append(" (re-authorize in Explore Mode below)")
        } else {
            append("not signed in (sign in under Explore Mode below)")
        }
    }

    private fun findPersistedPermission(uri: Uri): android.content.UriPermission? =
        contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }

    private fun releasePersistedPermission(uri: Uri) {
        val held = findPersistedPermission(uri)
        var flags = 0
        if (held != null) {
            if (held.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (held.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        if (flags == 0) {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        runCatching {
            contentResolver.releasePersistableUriPermission(uri, flags)
        }
    }

    private fun setButtonAvailability(button: Button, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1.0f else 0.45f
    }

    companion object {
        private const val EXTRA_REQUEST_MIC_PERMISSION = "extra_request_mic_permission"
        private const val EXTRA_RETURN_TO_OVERLAY = "extra_return_to_overlay"
        private const val STATE_RETURN_TO_OVERLAY_AFTER_MIC = "state_return_to_overlay_after_mic"

        fun launchMicPermissionRequest(context: Context) {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_REQUEST_MIC_PERMISSION, true)
                .putExtra(EXTRA_RETURN_TO_OVERLAY, true)
            context.startActivity(intent)
        }
    }
}

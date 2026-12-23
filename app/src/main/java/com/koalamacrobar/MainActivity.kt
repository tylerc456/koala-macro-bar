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
import android.widget.ScrollView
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
import com.koalamacrobar.explore.GmailWakePingConstants
import com.koalamacrobar.explore.GmailWakePingFormatter
import com.koalamacrobar.explore.GoogleDriveBridgeClient
import com.koalamacrobar.overlay.FloatingOverlayService
import com.koalamacrobar.relay.RelayConfig
import com.koalamacrobar.relay.RelayPreferences
import com.koalamacrobar.service.MacroAccessibilityService
import com.koalamacrobar.service.MacroExecutionBridge
import com.koalamacrobar.sync.HaloBgWriteResult
import com.koalamacrobar.sync.KoalaGrant
import com.koalamacrobar.sync.KoalaSyncConstants
import com.koalamacrobar.sync.KoalaSyncFormatter
import com.koalamacrobar.sync.KoalaSyncManager
import com.koalamacrobar.sync.KoalaSyncOperationKind
import com.koalamacrobar.sync.KoalaSyncOutcomeEvent
import com.koalamacrobar.sync.KoalaSyncPreferences
import com.koalamacrobar.sync.KoalaSyncPreflight
import com.koalamacrobar.sync.KoalaSyncPreflightResult
import com.koalamacrobar.sync.KoalaSyncStartResult
import com.koalamacrobar.sync.ProbeVerdict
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
    private lateinit var koalaSyncPrefs: KoalaSyncPreferences

    private lateinit var mainScrollView: ScrollView
    private lateinit var cardKoalaSync: View
    private lateinit var cardExploreDrive: View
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
    private lateinit var koalaWriteHaloBgButton: Button
    private lateinit var koalaSyncGateReasonText: TextView
    private lateinit var koalaAutoReloadCheckBox: CheckBox
    private lateinit var koalaProbeResultText: TextView
    private lateinit var koalaSyncSummaryText: TextView
    private lateinit var koalaSyncLogText: TextView
    private lateinit var koalaClearLogButton: Button
    private lateinit var driveAccountStatusText: TextView
    private lateinit var driveSignInOutButton: Button
    private lateinit var driveReadOnlyCheckBox: CheckBox
    private lateinit var legacyAskCheckBox: CheckBox
    private lateinit var exploreApprovalCheckBox: CheckBox
    private lateinit var lockPadToKoalaCheckBox: CheckBox
    private lateinit var relayEnabledCheckBox: CheckBox
    private lateinit var relayStatusText: TextView
    private lateinit var relayUrlEditText: EditText
    private lateinit var relayTokenEditText: EditText
    private lateinit var saveRelayButton: Button
    private lateinit var clearRelayTokenButton: Button
    private lateinit var exploreApprovalStatusText: TextView
    private lateinit var showExploreBannerForPadCheckBox: CheckBox
    private lateinit var emailWakePingEnabledCheckBox: CheckBox
    private lateinit var gmailAuthStatusText: TextView
    private lateinit var authorizeGmailButton: Button
    private lateinit var wakePingEmailEditText: EditText
    private lateinit var saveWakePingEmailButton: Button
    private lateinit var driveFolderStatusText: TextView
    private lateinit var exploreStatusText: TextView
    private lateinit var voiceAskStatusText: TextView
    private lateinit var wakePingStatusText: TextView
    private lateinit var exploreLogPathText: TextView
    private lateinit var jsonPathText: TextView
    private lateinit var jsonEditor: EditText

    private var flowJob: Job? = null
    private var updateJob: Job? = null
    private var isResumedForAuthRecovery: Boolean = false
    private var pendingInstallApk: File? = null
    private var pendingInstallTag: String? = null
    private var pendingReturnToOverlayAfterMic: Boolean = false
    private var pendingMicPermissionForPad: Boolean = false
    private var suppressAutoReloadToast: Boolean = false
    private var suppressExploreCheckboxToasts: Boolean = false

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
        val forPad = pendingMicPermissionForPad
        pendingReturnToOverlayAfterMic = false
        pendingMicPermissionForPad = false
        if (granted) {
            if (returnToOverlay) {
                if (forPad) {
                    FloatingOverlayService.notifyPadMicPermissionGranted(this)
                } else {
                    FloatingOverlayService.startVoiceAsk(this)
                }
                moveTaskToBack(true)
            } else {
                Toast.makeText(
                    this,
                    "Microphone permission granted for floating pad & Voice ASK.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            val permanentlyDenied = !shouldShowRequestPermissionRationale(
                Manifest.permission.RECORD_AUDIO
            )
            if (returnToOverlay) {
                if (forPad) {
                    FloatingOverlayService.notifyPadMicPermissionDenied(this, permanentlyDenied)
                } else {
                    FloatingOverlayService.notifyVoiceAskMicDenied(this, permanentlyDenied)
                }
            }
            if (permanentlyDenied) {
                AlertDialog.Builder(this)
                    .setTitle("Microphone Permission Required")
                    .setMessage(
                        "Microphone access was denied. Enable Microphone in Android App Settings " +
                            "to record voice instructions for Mark without leaving Koala."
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

    private val gmailConsentRecoveryLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            uiScope.launch {
                val tokenResult = runCatching { driveAuthManager.getGmailSendAccessToken() }
                tokenResult.onSuccess {
                    Toast.makeText(
                        this@MainActivity,
                        "Gmail send scope authorized for email wake pings.",
                        Toast.LENGTH_SHORT
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        err.message ?: "Gmail send authorization incomplete.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                refreshExploreSetupUi()
            }
        } else {
            refreshExploreSetupUi()
        }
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
        pendingMicPermissionForPad =
            savedInstanceState?.getBoolean(STATE_MIC_PERMISSION_FOR_PAD, false) ?: false

        repository = MacroRepository.getInstance(this)
        explorePrefs = ExplorePreferences(this)
        driveAuthManager = DriveAuthManager(this, explorePrefs)
        driveClient = GoogleDriveBridgeClient(tokenProvider = driveAuthManager)
        appUpdater = GitHubAppUpdater()
        koalaSyncPrefs = KoalaSyncPreferences(this)

        mainScrollView = findViewById(R.id.mainScrollView)
        cardKoalaSync = findViewById(R.id.cardKoalaSync)
        cardExploreDrive = findViewById(R.id.cardExploreDrive)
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
        koalaWriteHaloBgButton = findViewById(R.id.btnKoalaWriteHaloBg)
        koalaSyncGateReasonText = findViewById(R.id.tvKoalaSyncGateReason)
        koalaAutoReloadCheckBox = findViewById(R.id.cbKoalaAutoReload)
        koalaProbeResultText = findViewById(R.id.tvKoalaProbeResult)
        koalaSyncSummaryText = findViewById(R.id.tvKoalaSyncSummary)
        koalaSyncLogText = findViewById(R.id.tvKoalaSyncLog)
        koalaClearLogButton = findViewById(R.id.btnKoalaClearLog)
        driveAccountStatusText = findViewById(R.id.tvDriveAccountStatus)
        driveSignInOutButton = findViewById(R.id.btnDriveSignInOut)
        driveReadOnlyCheckBox = findViewById(R.id.cbDriveReadOnlyScope)
        legacyAskCheckBox = findViewById(R.id.cbLegacyAskMuse)
        exploreApprovalCheckBox = findViewById(R.id.cbExploreApproval)
        lockPadToKoalaCheckBox = findViewById(R.id.cbLockPadToKoala)
        relayEnabledCheckBox = findViewById(R.id.cbRelayEnabled)
        relayStatusText = findViewById(R.id.tvRelayStatus)
        relayUrlEditText = findViewById(R.id.etRelayUrl)
        relayTokenEditText = findViewById(R.id.etRelayToken)
        saveRelayButton = findViewById(R.id.btnSaveRelay)
        clearRelayTokenButton = findViewById(R.id.btnClearRelayToken)
        exploreApprovalStatusText = findViewById(R.id.tvExploreApprovalStatus)
        showExploreBannerForPadCheckBox = findViewById(R.id.cbShowExploreBannerForPad)
        emailWakePingEnabledCheckBox = findViewById(R.id.cbEmailWakePingEnabled)
        gmailAuthStatusText = findViewById(R.id.tvGmailAuthStatus)
        authorizeGmailButton = findViewById(R.id.btnAuthorizeGmail)
        wakePingEmailEditText = findViewById(R.id.etWakePingEmail)
        saveWakePingEmailButton = findViewById(R.id.btnSaveWakePingEmail)
        driveFolderStatusText = findViewById(R.id.tvDriveFolderStatus)
        exploreStatusText = findViewById(R.id.tvExploreStatus)
        voiceAskStatusText = findViewById(R.id.tvVoiceAskStatus)
        wakePingStatusText = findViewById(R.id.tvWakePingStatus)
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
        exploreApprovalCheckBox.isChecked = explorePrefs.approvalPollingEnabled
        lockPadToKoalaCheckBox.isChecked =
            com.koalamacrobar.overlay.InstructionsPadPreferences(this).lockPadToKoala
        refreshRelayUi()
        exploreApprovalStatusText.text =
            explorePrefs.lastApprovalStatus?.let { "Last approval: $it" } ?: ""
        showExploreBannerForPadCheckBox.isChecked = explorePrefs.showExploreBannerForPadSessions
        emailWakePingEnabledCheckBox.isChecked = explorePrefs.emailWakePingEnabled
        wakePingEmailEditText.setText(explorePrefs.wakePingRecipientEmail)
        koalaAutoReloadCheckBox.isChecked = koalaSyncPrefs.autoReloadAfterSync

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

        koalaWriteHaloBgButton.setOnClickListener {
            startKoalaHaloBgWrite()
        }

        koalaClearLogButton.setOnClickListener {
            KoalaSyncManager.clearLog(this)
            refreshKoalaSyncUi()
        }

        koalaAutoReloadCheckBox.setOnCheckedChangeListener { _, isChecked ->
            koalaSyncPrefs.autoReloadAfterSync = isChecked
            if (!suppressAutoReloadToast) {
                Toast.makeText(
                    this,
                    if (isChecked) {
                        "Auto-reload enabled (runs after sync when Koala is foreground)."
                    } else {
                        "Auto-reload disabled (toggle anytime in pad long-press menu)."
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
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
            if (!suppressExploreCheckboxToasts) {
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
        }

        showExploreBannerForPadCheckBox.setOnCheckedChangeListener { _, isChecked ->
            explorePrefs.showExploreBannerForPadSessions = isChecked
            if (!suppressExploreCheckboxToasts) {
                Toast.makeText(
                    this,
                    if (isChecked) {
                        "Explore banner will show during INSTRUCTIONS pad sessions."
                    } else {
                        "Explore banner hidden during INSTRUCTIONS pad loop (STOP stays in pad menu)."
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        emailWakePingEnabledCheckBox.setOnCheckedChangeListener { _, isChecked ->
            explorePrefs.emailWakePingEnabled = isChecked
            refreshExploreSetupUi()
            if (!suppressExploreCheckboxToasts) {
                Toast.makeText(
                    this,
                    if (isChecked) {
                        "Email wake ping enabled (${explorePrefs.wakePingRecipientEmail})."
                    } else {
                        "Email wake ping disabled."
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        authorizeGmailButton.setOnClickListener {
            handleAuthorizeGmailSend()
        }

        saveWakePingEmailButton.setOnClickListener {
            handleSaveWakePingEmail()
        }

        lockPadToKoalaCheckBox.setOnCheckedChangeListener { _, isChecked ->
            com.koalamacrobar.overlay.InstructionsPadPreferences(this).lockPadToKoala = isChecked
            FloatingOverlayService.refreshPadVisibility(this)
            if (!suppressExploreCheckboxToasts) {
                Toast.makeText(
                    this,
                    if (isChecked) "Pad locked to Koala (hidden in other apps)."
                    else "Pad visible in all apps.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        relayEnabledCheckBox.setOnCheckedChangeListener { _, isChecked ->
            RelayPreferences(this).enabled = isChecked
            refreshRelayUi()
            if (!suppressExploreCheckboxToasts) {
                Toast.makeText(
                    this,
                    if (isChecked) "Relay-first pad upload on (Drive fallback)."
                    else "Relay off — Drive upload unchanged.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        saveRelayButton.setOnClickListener { handleSaveRelay() }
        clearRelayTokenButton.setOnClickListener {
            RelayPreferences(this).clearToken()
            relayTokenEditText.setText("")
            refreshRelayUi()
            Toast.makeText(this, "Relay token cleared.", Toast.LENGTH_SHORT).show()
        }

        exploreApprovalCheckBox.setOnCheckedChangeListener { _, isChecked ->
            explorePrefs.approvalPollingEnabled = isChecked
            Toast.makeText(
                this,
                if (isChecked) {
                    "Chat-approved Explore on (pad service polls Drive)."
                } else {
                    "Chat-approved Explore off."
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
        handleFocusIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_RETURN_TO_OVERLAY_AFTER_MIC, pendingReturnToOverlayAfterMic)
        outState.putBoolean(STATE_MIC_PERMISSION_FOR_PAD, pendingMicPermissionForPad)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleFocusIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        isResumedForAuthRecovery = true
        suppressAutoReloadToast = true
        suppressExploreCheckboxToasts = true
        koalaAutoReloadCheckBox.isChecked = koalaSyncPrefs.autoReloadAfterSync
        showExploreBannerForPadCheckBox.isChecked = explorePrefs.showExploreBannerForPadSessions
        lockPadToKoalaCheckBox.isChecked =
            com.koalamacrobar.overlay.InstructionsPadPreferences(this).lockPadToKoala
        emailWakePingEnabledCheckBox.isChecked = explorePrefs.emailWakePingEnabled
        refreshRelayUi()
        if (!wakePingEmailEditText.hasFocus()) {
            wakePingEmailEditText.setText(explorePrefs.wakePingRecipientEmail)
        }
        suppressAutoReloadToast = false
        suppressExploreCheckboxToasts = false
        refreshPermissionStatuses()
        refreshExploreSetupUi()
        jsonEditor.setText(repository.readRawJson())
    }

    override fun onPause() {
        isResumedForAuthRecovery = false
        super.onPause()
    }

    override fun onDestroy() {
        updateJob?.cancel()
        flowJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun handleFocusIntent(intent: Intent?) {
        val target = when (intent?.getStringExtra(EXTRA_FOCUS_SECTION)) {
            SECTION_KOALA_SYNC -> cardKoalaSync
            SECTION_DRIVE_AUTH -> cardExploreDrive
            else -> null
        } ?: return
        mainScrollView.post {
            mainScrollView.smoothScrollTo(0, target.top)
        }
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
            launch {
                KoalaSyncManager.uiState.collectLatest {
                    refreshKoalaSyncUi()
                }
            }
            launch {
                KoalaSyncManager.outcomeEvents.collect { event ->
                    if (event is KoalaSyncOutcomeEvent.Error && isResumedForAuthRecovery) {
                        val recoveryIntent = event.authRecoveryIntent as? Intent
                        if (recoveryIntent != null) {
                            driveConsentRecoveryLauncher.launch(recoveryIntent)
                        }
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

    private fun handleAuthorizeGmailSend() {
        if (driveAuthManager.getLastSignedInAccount() == null) {
            Toast.makeText(
                this,
                "Sign in to Google to authorize Drive + Gmail Send.",
                Toast.LENGTH_SHORT
            ).show()
            googleSignInLauncher.launch(driveAuthManager.getGmailConsentSignInIntent())
            return
        }

        uiScope.launch {
            val result = runCatching { driveAuthManager.forceRefreshGmailSendToken() }
            result.onSuccess {
                Toast.makeText(
                    this@MainActivity,
                    "Gmail send scope authorized (${driveAuthManager.getSignedInEmail() ?: "signed in"}).",
                    Toast.LENGTH_SHORT
                ).show()
                refreshExploreSetupUi()
            }.onFailure { error ->
                if (error is DriveAuthException && error.recoveryIntent != null) {
                    gmailConsentRecoveryLauncher.launch(error.recoveryIntent)
                } else {
                    // Fallback to GoogleSignIn consent intent requesting gmail.send explicitly.
                    googleSignInLauncher.launch(driveAuthManager.getGmailConsentSignInIntent())
                }
            }
        }
    }

    private fun refreshRelayUi() {
        val relayPrefs = RelayPreferences(this)
        relayEnabledCheckBox.isChecked = relayPrefs.enabled
        if (!relayUrlEditText.hasFocus()) {
            relayUrlEditText.setText(relayPrefs.baseUrl)
        }
        relayTokenEditText.hint = if (relayPrefs.hasToken) {
            "Phone token saved (encrypted) — blank keeps it"
        } else {
            "Phone token (stored encrypted)"
        }
        relayStatusText.text = when {
            !relayPrefs.enabled -> "Relay off — Drive upload unchanged."
            relayPrefs.activeConfig() != null ->
                "Relay on: ${relayPrefs.baseUrl} (token saved, Drive fallback)."
            !relayPrefs.hasToken -> "Relay on but no token saved — Drive fallback will be used."
            else -> "Relay on but URL/token invalid — Drive fallback will be used."
        }
    }

    private fun handleSaveRelay() {
        val relayPrefs = RelayPreferences(this)
        val url = relayUrlEditText.text.toString().trim()
            .ifBlank { RelayConfig.DEFAULT_URL }
        val enteredToken = relayTokenEditText.text.toString().trim()
        val tokenToValidate = enteredToken.ifBlank { relayPrefs.loadToken().orEmpty() }
        val error = RelayConfig.validate(url, tokenToValidate)
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            return
        }
        relayPrefs.baseUrl = url
        if (enteredToken.isNotBlank()) {
            relayPrefs.saveToken(enteredToken)
            relayTokenEditText.setText("")
        }
        refreshRelayUi()
        Toast.makeText(this, "Relay settings saved.", Toast.LENGTH_SHORT).show()
    }

    private fun handleSaveWakePingEmail() {
        val raw = wakePingEmailEditText.text.toString().trim()
        val candidate = raw.ifBlank { GmailWakePingConstants.DEFAULT_RECIPIENT_EMAIL }
        if (!GmailWakePingFormatter.isValidEmail(candidate)) {
            Toast.makeText(
                this,
                "Enter a valid email address (e.g. ${GmailWakePingConstants.DEFAULT_RECIPIENT_EMAIL}).",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        explorePrefs.wakePingRecipientEmail = candidate
        wakePingEmailEditText.setText(candidate)
        Toast.makeText(this, "Wake ping recipient saved: $candidate", Toast.LENGTH_SHORT).show()
        refreshExploreSetupUi()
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

        val wakePingEnabled = explorePrefs.emailWakePingEnabled
        val gmailGranted = driveAuthManager.hasGmailSendScope()
        when {
            !wakePingEnabled -> {
                gmailAuthStatusText.text = "Disabled"
                gmailAuthStatusText.setTextColor(0xFF94A3B8.toInt())
                authorizeGmailButton.text = getString(R.string.btn_authorize_gmail)
            }
            email == null -> {
                setStatusBadge(gmailAuthStatusText, false, "", "Sign in to Google first")
                authorizeGmailButton.text = getString(R.string.btn_authorize_gmail)
            }
            gmailGranted -> {
                val scopes = driveAuthManager.grantedScopeUris()
                    .joinToString(", ") { it.substringAfterLast('/') }
                    .ifBlank { "via token" }
                setStatusBadge(gmailAuthStatusText, true, "Authorized ($email) · scopes: $scopes", "")
                authorizeGmailButton.text = "Verify Gmail"
            }
            else -> {
                setStatusBadge(gmailAuthStatusText, false, "", "Consent needed (tap Authorize)")
                authorizeGmailButton.text = getString(R.string.btn_authorize_gmail)
            }
        }

        val wakePingSummary = explorePrefs.lastWakePingSummary
        if (wakePingSummary != null) {
            wakePingStatusText.visibility = View.VISIBLE
            wakePingStatusText.text = "Last wake ping: $wakePingSummary"
        } else {
            wakePingStatusText.visibility = View.GONE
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
        val forPad = incoming.getBooleanExtra(EXTRA_MIC_FOR_INSTRUCTIONS_PAD, false)
        incoming.removeExtra(EXTRA_MIC_FOR_INSTRUCTIONS_PAD)

        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            if (returnToOverlay) {
                if (forPad) {
                    FloatingOverlayService.notifyPadMicPermissionGranted(this)
                } else {
                    FloatingOverlayService.startVoiceAsk(this)
                }
                moveTaskToBack(true)
            }
            return
        }

        pendingReturnToOverlayAfterMic = returnToOverlay
        pendingMicPermissionForPad = forPad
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
        if (KoalaSyncManager.isBusy) return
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
            KoalaSyncManager.appendLog(this, "Grant failed: $msg")
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            refreshKoalaSyncUi()
        }
    }

    private fun handleKoalaFolderGranted(treeUri: Uri, intentFlags: Int) {
        KoalaSyncManager.startGrantResolve(this, treeUri, intentFlags)
    }

    private fun handleKoalaResetGrant() {
        if (KoalaSyncManager.resetGrant(this)) {
            Toast.makeText(this, "Koala folder grant reset.", Toast.LENGTH_SHORT).show()
            refreshKoalaSyncUi()
        }
    }

    private fun startKoalaWriteProbe() {
        if (!KoalaSyncManager.startWriteProbe(this)) {
            refreshKoalaSyncUi()
        }
    }

    private fun startKoalaSongSync() {
        when (val result = KoalaSyncManager.startSongSync(this)) {
            KoalaSyncStartResult.Started,
            KoalaSyncStartResult.AlreadyRunning -> Unit
            is KoalaSyncStartResult.Blocked -> {
                Toast.makeText(this, result.blocked.message, Toast.LENGTH_LONG).show()
                refreshKoalaSyncUi()
            }
        }
    }

    private fun startKoalaHaloBgWrite() {
        KoalaSyncManager.writeHaloBackground(this) { result ->
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                when (result) {
                    is HaloBgWriteResult.Success -> {
                        Toast.makeText(
                            this,
                            "Wrote ${result.fileName} to Koala root (${result.bytesWritten} B).",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is HaloBgWriteResult.Failure -> {
                        Toast.makeText(this, result.reason, Toast.LENGTH_LONG).show()
                    }
                }
                refreshKoalaSyncUi()
            }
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
        val syncState = KoalaSyncManager.uiState.value
        val busy = syncState.isBusy
        val snapshot = KoalaSyncManager.readSnapshot(this)
        val preflight = KoalaSyncPreflight.evaluate(snapshot)
        val grant = snapshot.grant
        val persisted = grant?.let { KoalaSyncManager.findPersistedPermission(this, Uri.parse(it.treeUri)) }
        val driveSignedIn = snapshot.driveSignedIn
        val hasReadOnlyScope = snapshot.hasReadOnlyScope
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
        val probeMatchesGrant = grant?.folderKey != null && snapshot.probeFolderKey == grant.folderKey
        val verdict = if (probeMatchesGrant) snapshot.probeVerdict else null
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

        // 3. Gate controls & explicit reason (single source of truth via KoalaSyncPreflight).
        val canTestWrite = !busy && grant != null && persisted != null && grant.songsDocumentId != null
        val canSync = !busy && preflight is KoalaSyncPreflightResult.Ready
        val canWriteHaloBg = !busy && grant != null && persisted != null

        koalaTestWriteButton.text = if (syncState.activeOperation == KoalaSyncOperationKind.WRITE_PROBE) {
            getString(R.string.btn_koala_testing)
        } else {
            getString(R.string.btn_koala_test_write)
        }
        koalaSyncNowButton.text = if (syncState.isSyncing) {
            getString(R.string.btn_koala_syncing)
        } else {
            getString(R.string.btn_koala_sync_now)
        }
        koalaWriteHaloBgButton.text = if (syncState.activeOperation == KoalaSyncOperationKind.HALO_BG_WRITE) {
            getString(R.string.btn_koala_writing_halo)
        } else {
            getString(R.string.btn_koala_write_halo_bg)
        }

        setButtonAvailability(koalaGrantButton, !busy)
        setButtonAvailability(koalaResetGrantButton, !busy && grant != null)
        setButtonAvailability(koalaTestWriteButton, canTestWrite)
        setButtonAvailability(koalaSyncNowButton, canSync)
        setButtonAvailability(koalaWriteHaloBgButton, canWriteHaloBg)

        val (gateMessage, gateColor) = when {
            busy -> (syncState.busyLabel ?: "Working…") to 0xFF38BDF8.toInt()
            preflight is KoalaSyncPreflightResult.Blocked -> {
                val color = if (preflight.reason.isSevere) 0xFFFCA5A5.toInt() else 0xFFFBBF24.toInt()
                preflight.cardMessage to color
            }
            else -> {
                val tracked = koalaSyncPrefs.recordCount(grant?.folderKey)
                val uploaded = koalaSyncPrefs.uploadedInstructionCount(grant?.folderKey)
                val uploadNote = if (uploaded > 0) ", $uploaded instructions uploaded" else ""
                "Ready to sync ($tracked song${if (tracked == 1) "" else "s"} tracked$uploadNote)." to 0xFF34D399.toInt()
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
        append("Instructions inbox: Agent Bridge/").append(KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME).append('\n')
        append("Drive auth: ")
        if (driveSignedIn && hasReadOnlyScope) {
            append("signed in as ").append(driveEmail ?: "Google account").append(" (drive.file + drive.readonly OK)")
        } else if (driveSignedIn) {
            append(driveEmail ?: "signed in").append(" (MISSING drive.readonly — enable under Explore Mode below)")
        } else if (driveEmail != null) {
            append(driveEmail).append(" (re-authorize in Explore Mode below)")
        } else {
            append("not signed in (sign in under Explore Mode below)")
        }
    }

    private fun setButtonAvailability(button: Button, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1.0f else 0.45f
    }

    companion object {
        const val EXTRA_FOCUS_SECTION = "com.koalamacrobar.extra.FOCUS_SECTION"
        const val SECTION_KOALA_SYNC = "koala_sync"
        const val SECTION_DRIVE_AUTH = "drive_auth"

        private const val EXTRA_REQUEST_MIC_PERMISSION = "extra_request_mic_permission"
        private const val EXTRA_RETURN_TO_OVERLAY = "extra_return_to_overlay"
        private const val EXTRA_MIC_FOR_INSTRUCTIONS_PAD = "extra_mic_for_instructions_pad"
        private const val STATE_RETURN_TO_OVERLAY_AFTER_MIC = "state_return_to_overlay_after_mic"
        private const val STATE_MIC_PERMISSION_FOR_PAD = "state_mic_permission_for_pad"

        fun createOpenIntent(context: Context, focusSection: String? = null): Intent =
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (focusSection != null) {
                    putExtra(EXTRA_FOCUS_SECTION, focusSection)
                }
            }

        fun launchMicPermissionRequest(
            context: Context,
            forInstructionsPad: Boolean = false
        ) {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_REQUEST_MIC_PERMISSION, true)
                .putExtra(EXTRA_RETURN_TO_OVERLAY, true)
                .putExtra(EXTRA_MIC_FOR_INSTRUCTIONS_PAD, forInstructionsPad)
            context.startActivity(intent)
        }
    }
}

package com.koalamacrobar.overlay

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.koalamacrobar.BuildConfig
import com.koalamacrobar.MainActivity
import com.koalamacrobar.R
import com.koalamacrobar.data.MacroDefinition
import com.koalamacrobar.data.MacroRepository
import com.koalamacrobar.explore.AndroidVoiceRecorder
import com.koalamacrobar.explore.DriveAuthManager
import com.koalamacrobar.explore.DriveRetryPolicy
import com.koalamacrobar.explore.ExploreApprovalDecision
import com.koalamacrobar.explore.ExploreApprovalValidator
import com.koalamacrobar.explore.ExploreConstants
import com.koalamacrobar.explore.ExploreForegroundService
import com.koalamacrobar.explore.ExplorePreferences
import com.koalamacrobar.explore.ExploreSessionManager
import com.koalamacrobar.explore.ExploreSessionOrigin
import com.koalamacrobar.explore.ExploreState
import com.koalamacrobar.explore.GoogleDriveBridgeClient
import com.koalamacrobar.explore.GoogleGmailWakePingClient
import com.koalamacrobar.explore.VoiceAskCoordinator
import com.koalamacrobar.explore.VoiceAskJsonCodec
import com.koalamacrobar.explore.VoiceAskUploader
import com.koalamacrobar.relay.RelayClient
import com.koalamacrobar.relay.RelayPreferences
import com.koalamacrobar.service.AccessibilityKoalaUiDriver
import com.koalamacrobar.service.MacroExecutionBridge
import com.koalamacrobar.service.MacroRunState
import com.koalamacrobar.sync.AutoReloadDecision
import com.koalamacrobar.sync.AutoReloadPlan
import com.koalamacrobar.sync.DriveInstructionsUploadTarget
import com.koalamacrobar.sync.DriveKoalaSongSource
import com.koalamacrobar.sync.KoalaAutoReloadPlanner
import com.koalamacrobar.sync.KoalaReloadResult
import com.koalamacrobar.sync.KoalaSongReloadRunner
import com.koalamacrobar.sync.CurrentSongDetector
import com.koalamacrobar.sync.CurrentSongHandoffStore
import com.koalamacrobar.sync.HandoffCapture
import com.koalamacrobar.sync.HandoffRecord
import com.koalamacrobar.sync.KoalaSyncConstants
import com.koalamacrobar.sync.SafKoalaSongsFolder
import com.koalamacrobar.sync.KoalaSyncManager
import com.koalamacrobar.sync.KoalaSyncOutcomeEvent
import com.koalamacrobar.sync.KoalaSyncPreferences
import com.koalamacrobar.sync.KoalaSyncStartResult
import com.koalamacrobar.update.UpdateReleaseParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

class FloatingOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var repository: MacroRepository
    private lateinit var explorePrefs: ExplorePreferences
    private lateinit var driveAuthManager: DriveAuthManager
    private lateinit var pillPrefs: PillPreferences
    private lateinit var padPrefs: InstructionsPadPreferences
    private lateinit var koalaSyncPrefs: KoalaSyncPreferences

    // Single floating Koala INSTRUCTIONS pad views
    private var rootView: View? = null
    private var padRootContainer: View? = null
    private var padGlowRing: View? = null
    private var padStatusDot: View? = null
    private var padTopBadge: TextView? = null
    private var padWaveformView: KoalaPadWaveformView? = null
    private var padLabelView: TextView? = null
    private var padLightbulbView: ImageView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var glowAnimator: ObjectAnimator? = null
    private var currentGlowMode: GlowMode = GlowMode.NONE

    private var instructionsPadController: InstructionsPadController? = null
    private var padMenuController: InstructionsPadMenuController? = null
    private var textInstructionController: TextInstructionOverlayController? = null
    private var padErrorController: InstructionsPadErrorController? = null

    private var isMicForegroundActive: Boolean = false
    private var isDestroying: Boolean = false
    private var calibrationController: CalibrationOverlayController? = null
    private var syncStatusController: SyncStatusOverlayController? = null
    private var trackingOverlaySync: Boolean = false
    private var padOwnsCurrentSync: Boolean = false
    private var pendingForceReload: Boolean = false
    private var autoReloadJob: Job? = null
    private var isAutoReloading: Boolean = false
    private var voiceAskOverlayController: VoiceAskOverlayController? = null
    private var voiceAskCoordinator: VoiceAskCoordinator? = null
    private var voiceAskStateJob: Job? = null
    private var approvalPollJob: Job? = null
    private var padLockJob: Job? = null
    private var padHiddenByLock: Boolean = false
    private var cachedExploreFolderId: String? = null

    private enum class GlowMode { NONE, IDLE, RECORDING, WORKING, READY }

    private sealed interface AwaitSyncResult {
        data class Completed(val event: KoalaSyncOutcomeEvent.Completed) : AwaitSyncResult
        data class Blocked(
            val title: String,
            val message: String,
            val focusDriveAuth: Boolean
        ) : AwaitSyncResult
        data class Failed(val message: String) : AwaitSyncResult
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        repository = MacroRepository.getInstance(this)
        explorePrefs = ExplorePreferences(this)
        driveAuthManager = DriveAuthManager(this, explorePrefs)
        pillPrefs = PillPreferences(this)
        padPrefs = InstructionsPadPreferences(this)
        koalaSyncPrefs = KoalaSyncPreferences(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START

        if (action == ACTION_STOP) {
            stopEverythingAndSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Grant 'Display over other apps' permission first.",
                Toast.LENGTH_LONG
            ).show()
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground(includeMicrophone = isMicForegroundActive)
        _isRunning.value = true

        if (rootView == null) {
            ensureInstructionsPadController()
            attachFloatingPad()
            observeFlows()
        }
        startApprovalPolling()

        when (action) {
            ACTION_START_CALIBRATION -> openCalibrationMode()
            ACTION_RELOAD_MACROS -> {
                repository.reload()
            }
            ACTION_START_VOICE_ASK -> {
                ensureVoiceAskCoordinator().openAndStartRecording()
            }
            ACTION_VOICE_ASK_MIC_DENIED -> {
                val permanentlyDenied = intent?.getBooleanExtra(EXTRA_PERMANENTLY_DENIED, false) ?: false
                ensureVoiceAskCoordinator().notifyMicPermissionDenied(permanentlyDenied)
            }
            ACTION_PAD_MIC_GRANTED -> {
                ensureInstructionsPadController().onMicPermissionGranted()
            }
            ACTION_PAD_MIC_DENIED -> {
                val permanentlyDenied = intent?.getBooleanExtra(EXTRA_PERMANENTLY_DENIED, false) ?: false
                ensureInstructionsPadController().onMicPermissionDenied(permanentlyDenied)
            }
            ACTION_REFRESH_PAD_VISIBILITY -> {
                padLockJob?.cancel()
                padLockJob = null
                applyPadLockVisibility(MacroExecutionBridge.foregroundPackage.value)
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isDestroying = true
        padLockJob?.cancel()
        padLockJob = null
        stopGlowAnimation()
        cancelAutoReload()
        teardownVoiceAsk()
        instructionsPadController?.destroy()
        instructionsPadController = null
        padMenuController?.dismiss()
        padMenuController = null
        textInstructionController?.dismiss()
        textInstructionController = null
        padErrorController?.dismissPopup()
        padErrorController = null
        calibrationController?.dismiss()
        calibrationController = null
        syncStatusController?.dismiss()
        syncStatusController = null
        removeOverlayView()
        _isRunning.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Chat-approved Explore: poll Agent Bridge/explore for explore-approval.json.
     * Mark writes it only after Tyler taps Approve in Muse chat. Single-use
     * nonce + 5-minute expiry; STOP banner always ends the session.
     */
    private fun startApprovalPolling() {
        if (approvalPollJob?.isActive == true) return
        approvalPollJob = serviceScope.launch(Dispatchers.IO) {
            while (true) {
                delay(APPROVAL_POLL_INTERVAL_MS)
                runCatching { pollExploreApprovalOnce() }
            }
        }
    }

    private suspend fun pollExploreApprovalOnce() {
        if (!explorePrefs.approvalPollingEnabled) return
        if (ExploreSessionManager.isRunning.value) return
        if (!driveAuthManager.isSignedInWithRequiredScopes()) return
        val bridgeFolderId = explorePrefs.bridgeFolderId?.takeIf { it.isNotBlank() } ?: return
        val drive = GoogleDriveBridgeClient(
            tokenProvider = driveAuthManager,
            retryPolicy = DriveRetryPolicy(maxAttempts = 1)
        )
        val exploreFolderId = cachedExploreFolderId
            ?: drive.findOrCreateFolder(ExploreConstants.EXPLORE_SUBFOLDER_NAME, bridgeFolderId).id
                .also { cachedExploreFolderId = it }
        val file = drive.findFileByName(exploreFolderId, ExploreApprovalValidator.FILE_NAME)
            ?: return
        val approval = ExploreApprovalValidator.parse(drive.downloadText(file.id))
        when (val decision = ExploreApprovalValidator.validate(
            approval = approval,
            nowEpochMs = System.currentTimeMillis(),
            lastSeenNonce = explorePrefs.lastApprovalNonce,
            enabled = explorePrefs.approvalPollingEnabled,
            exploreAlreadyRunning = ExploreSessionManager.isRunning.value
        )) {
            is ExploreApprovalDecision.Accept -> {
                explorePrefs.lastApprovalNonce = decision.approval.nonce
                explorePrefs.lastApprovalStatus =
                    "Approved: ${decision.approval.task}"
                withContext(Dispatchers.Main.immediate) {
                    Toast.makeText(
                        this@FloatingOverlayService,
                        "Explore approved: ${decision.approval.task}",
                        Toast.LENGTH_LONG
                    ).show()
                    ExploreForegroundService.start(this@FloatingOverlayService)
                }
            }
            is ExploreApprovalDecision.Reject -> {
                if (approval != null && approval.nonce != explorePrefs.lastApprovalNonce) {
                    explorePrefs.lastApprovalStatus = "Rejected: ${decision.reason}"
                }
            }
        }
    }

    private fun startAsForeground(includeMicrophone: Boolean = false): Result<Unit> {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val contentText = if (includeMicrophone) {
            getString(R.string.overlay_notification_recording_text)
        } else {
            getString(R.string.overlay_notification_text)
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_koala_pill)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.action_close_bar), stopIntent)
            .build()

        val serviceType = if (includeMicrophone) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }

        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                serviceType
            )
            isMicForegroundActive = includeMicrophone
            Result.success(Unit)
        } catch (e: SecurityException) {
            Result.failure(
                SecurityException(
                    "Android blocked microphone foreground service (${e.message ?: "check Microphone permission or Android background mic restriction"}).",
                    e
                )
            )
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    "Could not activate microphone foreground service: ${e.message ?: e.javaClass.simpleName}",
                    e
                )
            )
        }
    }

    // ---- Floating INSTRUCTIONS Pad setup ------------------------------------------------

    /**
     * Best-effort SAVE (tap SAVE if Koala's save dialog is showing), then capture the most
     * recently modified song as the handoff base. Unsaved in-RAM edits Koala has not written
     * to its songs folder cannot be captured; metadata names the song so Mark knows.
     */
    private suspend fun captureCurrentSongForHandoff(): HandoffCapture? {
        runCatching {
            if (MacroExecutionBridge.isConnected() && MacroExecutionBridge.isKoalaForeground()) {
                val wm = getSystemService(WindowManager::class.java)
                val bounds = wm.maximumWindowMetrics.bounds
                val snapshot = MacroExecutionBridge.captureKoalaUiSnapshot(bounds.width(), bounds.height())
                val saveNode = snapshot?.nodes?.firstOrNull {
                    it.text?.trim().equals("SAVE", ignoreCase = true) ||
                        it.contentDescription?.trim().equals("SAVE", ignoreCase = true)
                }
                if (saveNode != null && bounds.width() > 0 && bounds.height() > 0) {
                    MacroExecutionBridge.dispatchTap(
                        saveNode.bounds.centerX / bounds.width().toFloat(),
                        saveNode.bounds.centerY / bounds.height().toFloat(),
                        50L
                    )
                    delay(600L)
                }
            }
        }
        val grant = koalaSyncPrefs.loadGrant() ?: return null
        val songsId = grant.songsDocumentId ?: return null
        val folder = SafKoalaSongsFolder(this, Uri.parse(grant.treeUri), songsId)
        val entry = CurrentSongDetector.detect(folder.listChildren()) ?: return null
        val store = CurrentSongHandoffStore(File(cacheDir, "handoff"))
        val tmp = File(cacheDir, "handoff-capture.tmp")
        val (size, md5) = CurrentSongDetector.copyOut(folder, entry, tmp)
        val record = HandoffRecord(entry.name, entry.documentId, System.currentTimeMillis(), md5, size)
        store.save(record, tmp)
        tmp.delete()
        return store.load()
    }

    private fun ensureInstructionsPadController(): InstructionsPadController {
        val existing = instructionsPadController
        if (existing != null) return existing

        val appVersion = UpdateReleaseParser.formatInstalledVersion(
            versionName = BuildConfig.VERSION_NAME,
            buildNumber = BuildConfig.BUILD_NUMBER,
            commitSha = BuildConfig.COMMIT_SHA
        )
        val padDriveClient = GoogleDriveBridgeClient(
            tokenProvider = driveAuthManager,
            retryPolicy = DriveRetryPolicy(
                maxAttempts = 3,
                initialBackoffMs = 1_000L,
                maxBackoffMs = 3_000L,
                jitterRatio = 0.1
            ),
            httpClient = GoogleDriveBridgeClient.defaultHttpClient().newBuilder()
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
        )
        val voiceAskUploader = VoiceAskUploader(
            drive = padDriveClient,
            screenshotCapture = { outputFile ->
                if (MacroExecutionBridge.isConnected()) {
                    MacroExecutionBridge.captureScreenshot(outputFile)
                } else {
                    Result.failure(IllegalStateException("Accessibility service is not connected."))
                }
            },
            tempDir = File(cacheDir, "pad_voice_screenshots"),
            appVersion = appVersion
        )
        val inboxTarget = DriveInstructionsUploadTarget(
            driveClient = padDriveClient,
            bridgeFolderId = KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID,
            inboxFolderName = KoalaSyncConstants.INSTRUCTIONS_INBOX_FOLDER_NAME
        )
        val relayPrefs = RelayPreferences(this)
        val relayClient = RelayClient(configProvider = { relayPrefs.activeConfig() })
        val padUploader = InstructionsPadUploader(
            voiceAskUploader = voiceAskUploader,
            inboxTarget = inboxTarget,
            tempDir = File(cacheDir, "pad_instructions_upload"),
            deviceName = buildDeviceLabel(),
            appVersion = appVersion,
            captureCurrentSong = { captureCurrentSongForHandoff() },
            relayUploaderProvider = {
                if (relayPrefs.activeConfig() != null) relayClient else null
            }
        )
        val songSource = DriveKoalaSongSource(
            driveClient = padDriveClient,
            folderId = KoalaSyncConstants.AGENT_BRIDGE_FOLDER_ID,
            tokenProvider = driveAuthManager
        )
        val wakePingClient = GoogleGmailWakePingClient(
            tokenProvider = driveAuthManager,
            isEnabled = { explorePrefs.emailWakePingEnabled },
            getRecipientEmail = { explorePrefs.wakePingRecipientEmail }
        )

        val controller = InstructionsPadController(
            scope = serviceScope,
            recorder = AndroidVoiceRecorder(this),
            uploader = padUploader,
            storageDir = File(filesDir, "instructions_pad"),
            hasMicPermission = {
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            },
            isDriveConfigured = { driveAuthManager.isSignedInWithRequiredScopes() },
            getBridgeFolderId = { explorePrefs.bridgeFolderId },
            runPreRecordSync = { onPhase ->
                runPadPreRecordSync(onPhase)
            },
            runReadySyncAndReload = { onPhase ->
                runPadReadySyncAndReload(onPhase)
            },
            listDriveSongs = {
                runCatching { songSource.listSongs() }
            },
            getSyncedRecords = {
                val folderKey = koalaSyncPrefs.loadGrant()?.folderKey
                if (folderKey != null) koalaSyncPrefs.records(folderKey) else emptyList()
            },
            onAcquireMicForeground = { startAsForeground(includeMicrophone = true) },
            onReleaseMicForeground = {
                if (isMicForegroundActive && !isDestroying) {
                    startAsForeground(includeMicrophone = false)
                }
            },
            onBeforeScreenshot = {
                withContext(Dispatchers.Main.immediate) {
                    setPadTemporarilyHidden(true)
                    delay(80L)
                }
            },
            onAfterScreenshot = {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    setPadTemporarilyHidden(false)
                }
            },
            onStartExplorePolling = { result ->
                if (MacroExecutionBridge.isConnected()) {
                    ExploreForegroundService.startPreparedSession(
                        context = this,
                        sessionFolder = result.sessionFolder,
                        initialStepAlreadyUploaded = result.screenshotUploaded,
                        screenWidth = result.screenWidth,
                        screenHeight = result.screenHeight,
                        origin = ExploreSessionOrigin.INSTRUCTIONS_PAD
                    )
                }
            },
            onStopExplorePolling = {
                if (ExploreSessionManager.isRunning.value) {
                    ExploreForegroundService.stop(this, silent = true)
                }
            },
            onShowErrorDetail = { error ->
                padMenuController?.dismiss()
                padErrorController?.show(error)
            },
            onRequestMicPermission = {
                MainActivity.launchMicPermissionRequest(
                    context = this,
                    forInstructionsPad = true
                )
            },
            onOpenDriveSetup = { openDashboard(MainActivity.SECTION_DRIVE_AUTH) },
            onOpenSyncSetup = { openDashboard(MainActivity.SECTION_KOALA_SYNC) },
            onStillWorkingFeedback = {
                Toast.makeText(
                    this,
                    "Mark is still working — no updated song in Drive yet.",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onStatusLog = { summary ->
                explorePrefs.lastVoiceAskSummary = summary
                KoalaSyncManager.appendLog(this, summary)
            },
            wakePingSender = wakePingClient,
            relayResultChecker = { bundleId -> relayClient.isResultReady(bundleId) },
            getActiveSongName = { resolveActiveKoalaSongName() },
            onWakePingLog = { summary ->
                explorePrefs.lastWakePingSummary = summary
            }
        )
        instructionsPadController = controller
        return controller
    }

    private fun showTextInstructionDialog() {
        val controller = textInstructionController ?: TextInstructionOverlayController(
            context = this,
            windowManager = windowManager,
            onSubmit = { text -> ensureInstructionsPadController().startTextInstruction(text) }
        ).also { textInstructionController = it }
        controller.show()
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun attachFloatingPad() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_instructions_pad, null)

        padRootContainer = view.findViewById(R.id.padRootContainer)
        padGlowRing = view.findViewById(R.id.padGlowRing)
        padStatusDot = view.findViewById(R.id.padStatusDot)
        padTopBadge = view.findViewById(R.id.tvPadTopBadge)
        padWaveformView = view.findViewById(R.id.padWaveformView)
        padLabelView = view.findViewById(R.id.tvPadLabel)
        padLightbulbView = view.findViewById(R.id.ivPadLightbulb)

        syncStatusController = SyncStatusOverlayController(
            context = this,
            windowManager = windowManager,
            scope = serviceScope,
            isExploreBannerShowing = { ExploreSessionManager.isBannerVisible.value }
        )

        padMenuController = InstructionsPadMenuController(
            context = this,
            windowManager = windowManager,
            onSyncNow = { handleSyncButtonClick(forceReload = false) },
            onAskVoice = { handleAskButtonClick() },
            onExplore = { handleExploreToggleFromMenu() },
            onLayoutCleanup = { ensureInstructionsPadController().startLayoutCleanup() },
            onTextInstruction = { showTextInstructionDialog() },
            onStop = { handleGlobalStop() },
            onToggleAutoReload = { toggleAutoReloadSetting() },
            onToggleTransparency = { toggleIdleTransparencySetting() },
            onResetPosition = { resetPadPositionToDefault() },
            onCalibrate = { openCalibrationMode() },
            onRunMacro = { macro -> triggerMacro(macro) },
            onOpenApp = { openDashboard() },
            onCloseOverlay = { stopEverythingAndSelf() }
        )

        padErrorController = InstructionsPadErrorController(
            context = this,
            windowManager = windowManager,
            onRetry = { instructionsPadController?.retryFromError() },
            onRecordAnyway = { instructionsPadController?.recordAnywayFromError() },
            onDismissError = { instructionsPadController?.dismissError() }
        )

        val bounds = windowManager.currentWindowMetrics.bounds
        val density = resources.displayMetrics.density
        val defaultRect = PadGeometry.defaultRect(
            screenWidth = bounds.width(),
            screenHeight = bounds.height(),
            density = density
        )
        val savedPos = padPrefs.loadSavedPosition()
        val (startX, startY) = if (savedPos != null) {
            PadGeometry.clampPosition(
                x = savedPos.first,
                y = savedPos.second,
                padWidth = defaultRect.width,
                padHeight = defaultRect.height,
                screenWidth = bounds.width(),
                screenHeight = bounds.height()
            )
        } else {
            defaultRect.x to defaultRect.y
        }

        val params = WindowManager.LayoutParams(
            defaultRect.width,
            defaultRect.height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = startY
        }

        attachPadTouchHandler(view, params)

        windowManager.addView(view, params)
        rootView = view
        layoutParams = params

        renderAccessibilityDot(MacroExecutionBridge.serviceConnected.value)
        renderPadState(instructionsPadController?.state?.value ?: InstructionsPadState.Idle)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPadTouchHandler(
        padView: View,
        params: WindowManager.LayoutParams
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            if (!dragging) {
                longPressTriggered = true
                padView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                openLongPressMenu()
            }
        }

        padView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    longPressTriggered = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, longPressTimeoutMs)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPressTriggered) return@setOnTouchListener true
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (dragging) {
                        val bounds = windowManager.currentWindowMetrics.bounds
                        val padW = padView.width.takeIf { it > 0 } ?: params.width
                        val padH = padView.height.takeIf { it > 0 } ?: params.height
                        val (clampedX, clampedY) = PadGeometry.clampPosition(
                            x = initialX + dx,
                            y = initialY + dy,
                            padWidth = padW,
                            padHeight = padH,
                            screenWidth = bounds.width(),
                            screenHeight = bounds.height()
                        )
                        params.x = clampedX
                        params.y = clampedY
                        runCatching { windowManager.updateViewLayout(padView, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (dragging) {
                        padPrefs.savePosition(params.x, params.y)
                    } else if (!longPressTriggered) {
                        padMenuController?.dismiss()
                        instructionsPadController?.onPadTapped()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun observeFlows() {
        serviceScope.launch {
            instructionsPadController?.state?.collectLatest { state ->
                renderPadState(state)
                if (state !is InstructionsPadState.Error) {
                    padErrorController?.dismissPopup()
                }
                if (padLockJob?.isActive != true) {
                    applyPadLockVisibility(MacroExecutionBridge.foregroundPackage.value)
                }
            }
        }

        serviceScope.launch {
            MacroExecutionBridge.serviceConnected.collectLatest { connected ->
                renderAccessibilityDot(connected)
            }
        }

        serviceScope.launch {
            MacroExecutionBridge.foregroundPackage.collect { pkg ->
                // Debounce app-switch flicker (recents, dialogs) before hiding/showing.
                padLockJob?.cancel()
                padLockJob = serviceScope.launch {
                    delay(PAD_LOCK_DEBOUNCE_MS)
                    applyPadLockVisibility(pkg)
                }
            }
        }

        serviceScope.launch {
            MacroExecutionBridge.koalaForegroundEvents.collect {
                instructionsPadController?.onKoalaForegrounded()
            }
        }

        serviceScope.launch {
            ExploreSessionManager.state.collectLatest {
                renderPadState(instructionsPadController?.state?.value ?: InstructionsPadState.Idle)
            }
        }

        serviceScope.launch {
            MacroExecutionBridge.runState.collectLatest { state ->
                if (state is MacroRunState.Error) {
                    Toast.makeText(this@FloatingOverlayService, state.message, Toast.LENGTH_SHORT).show()
                }
            }
        }

        serviceScope.launch {
            KoalaSyncManager.uiState.collectLatest { syncState ->
                if (trackingOverlaySync &&
                    !padOwnsCurrentSync &&
                    syncState.isSyncing &&
                    calibrationController?.isShowing != true
                ) {
                    syncStatusController?.showSyncing(
                        syncState.progressDetail ?: getString(R.string.btn_koala_syncing)
                    )
                }
            }
        }

        serviceScope.launch {
            KoalaSyncManager.outcomeEvents.collect { event ->
                if (padOwnsCurrentSync) return@collect
                val wasOverlaySync = trackingOverlaySync
                val canShowOverlay = calibrationController?.isShowing != true
                when (event) {
                    is KoalaSyncOutcomeEvent.Completed -> {
                        trackingOverlaySync = false
                        val forceReload = if (wasOverlaySync) pendingForceReload else false
                        pendingForceReload = false
                        handleOverlaySyncCompleted(
                            event = event,
                            forceReload = forceReload,
                            canShowOverlay = canShowOverlay,
                            showSkipBanner = wasOverlaySync
                        )
                    }
                    is KoalaSyncOutcomeEvent.Error -> {
                        if (!wasOverlaySync) return@collect
                        trackingOverlaySync = false
                        pendingForceReload = false
                        if (canShowOverlay) {
                            val focus = if (event.authRecoveryIntent != null) {
                                MainActivity.SECTION_DRIVE_AUTH
                            } else {
                                MainActivity.SECTION_KOALA_SYNC
                            }
                            syncStatusController?.showError(
                                message = event.message,
                                onOpenMacroBar = { openDashboard(focus) }
                            )
                        }
                    }
                    is KoalaSyncOutcomeEvent.Blocked -> {
                        // Handled synchronously from KoalaSyncManager.startSongSync() return value.
                    }
                }
            }
        }
    }

    // ---- Pad rendering ------------------------------------------------------------------

    private fun renderPadState(state: InstructionsPadState) {
        val container = padRootContainer ?: return
        val label = padLabelView ?: return
        val topBadge = padTopBadge ?: return
        val waveform = padWaveformView ?: return

        val exploring = ExploreSessionManager.state.value is ExploreState.Running

        // Light bulb + IDEA label only when idle; other states keep text labels.
        padLightbulbView?.visibility =
            if (state is InstructionsPadState.Idle) View.VISIBLE else View.GONE

        when (state) {
            is InstructionsPadState.Idle -> {
                container.setBackgroundResource(R.drawable.bg_pad_idle)
                label.text = getString(R.string.pad_label_idea)
                label.setTextColor(0xFF1C1917.toInt())
                topBadge.text = if (exploring) "EXP" else ""
                topBadge.setTextColor(0xFF422006.toInt())
                waveform.setMode(KoalaPadWaveformView.Mode.IDLE)
                container.alpha = if (padPrefs.semiTransparentIdle) {
                    InstructionsPadConstants.SEMI_TRANSPARENT_IDLE_ALPHA
                } else {
                    1.0f
                }
                setGlowMode(GlowMode.IDLE)
            }
            is InstructionsPadState.SyncingBeforeRecord -> {
                container.setBackgroundResource(R.drawable.bg_pad_syncing)
                label.text = getString(R.string.pad_label_syncing)
                label.setTextColor(0xFFE0F2FE.toInt())
                topBadge.text = "SYNC"
                topBadge.setTextColor(0xFF7DD3FC.toInt())
                waveform.setMode(KoalaPadWaveformView.Mode.SYNCING)
                container.alpha = 1.0f
                setGlowMode(GlowMode.NONE)
            }
            is InstructionsPadState.Recording -> {
                container.setBackgroundResource(R.drawable.bg_pad_recording)
                label.text = getString(R.string.pad_label_recording)
                label.setTextColor(0xFFFFFFFF.toInt())
                topBadge.text = VoiceAskJsonCodec.formatDuration(state.elapsedMs)
                topBadge.setTextColor(0xFFFEE2E2.toInt())
                waveform.setMode(KoalaPadWaveformView.Mode.RECORDING)
                waveform.pushAmplitude(state.amplitude)
                container.alpha = 1.0f
                setGlowMode(GlowMode.RECORDING)
            }
            is InstructionsPadState.Uploading -> {
                container.setBackgroundResource(R.drawable.bg_pad_uploading)
                label.text = getString(R.string.pad_label_uploading)
                label.setTextColor(0xFFE0E7FF.toInt())
                topBadge.text = VoiceAskJsonCodec.formatDuration(state.durationMs)
                topBadge.setTextColor(0xFFC7D2FE.toInt())
                waveform.setMode(KoalaPadWaveformView.Mode.SYNCING)
                container.alpha = 1.0f
                setGlowMode(GlowMode.NONE)
            }
            is InstructionsPadState.Working -> {
                container.setBackgroundResource(R.drawable.bg_pad_working)
                label.text = getString(R.string.pad_label_working)
                label.setTextColor(0xFFF5F3FF.toInt())
                topBadge.text = when {
                    state.checkingNow -> "CHK"
                    exploring -> "EXP"
                    else -> ""
                }
                topBadge.setTextColor(0xFFC4B5FD.toInt())
                waveform.setMode(KoalaPadWaveformView.Mode.WORKING)
                container.alpha = 1.0f
                setGlowMode(GlowMode.WORKING)
            }
            is InstructionsPadState.Ready -> {
                container.setBackgroundResource(R.drawable.bg_pad_ready)
                label.text = getString(R.string.pad_label_ready)
                label.setTextColor(0xFFFFFFFF.toInt())
                topBadge.text = if (state.changedSongNames.size > 1) {
                    "${state.changedSongNames.size} NEW"
                } else {
                    "NEW"
                }
                topBadge.setTextColor(0xFFFEF08A.toInt())
                waveform.setMode(KoalaPadWaveformView.Mode.READY)
                container.alpha = 1.0f
                setGlowMode(GlowMode.READY)
            }
            is InstructionsPadState.SyncingAndReloading -> {
                container.setBackgroundResource(R.drawable.bg_pad_syncing)
                label.text = getString(
                    if (state.isReloading) R.string.pad_label_reloading else R.string.pad_label_syncing
                )
                label.setTextColor(0xFFE0F2FE.toInt())
                topBadge.text = if (state.isReloading) "LOAD" else "SYNC"
                topBadge.setTextColor(0xFF7DD3FC.toInt())
                waveform.setMode(KoalaPadWaveformView.Mode.SYNCING)
                container.alpha = 1.0f
                setGlowMode(GlowMode.NONE)
            }
            is InstructionsPadState.Error -> {
                container.setBackgroundResource(R.drawable.bg_pad_error)
                label.text = getString(R.string.pad_label_error)
                label.setTextColor(0xFFFFEDD5.toInt())
                topBadge.text = "ERR"
                topBadge.setTextColor(0xFFFDBA74.toInt())
                waveform.setMode(KoalaPadWaveformView.Mode.ERROR)
                container.alpha = 1.0f
                setGlowMode(GlowMode.NONE)
            }
        }
    }

    private fun setGlowMode(mode: GlowMode) {
        if (currentGlowMode == mode) return
        currentGlowMode = mode
        stopGlowAnimation()

        val ring = padGlowRing ?: return
        when (mode) {
            GlowMode.NONE -> {
                ring.alpha = 0f
            }
            GlowMode.IDLE -> {
                startPulseAnimator(ring, fromAlpha = 0.05f, toAlpha = 0.40f, durationMs = 1_800L)
            }
            GlowMode.RECORDING -> {
                startPulseAnimator(ring, fromAlpha = 0.18f, toAlpha = 0.85f, durationMs = 520L)
            }
            GlowMode.WORKING -> {
                startPulseAnimator(ring, fromAlpha = 0.10f, toAlpha = 0.50f, durationMs = 1_200L)
            }
            GlowMode.READY -> {
                startPulseAnimator(ring, fromAlpha = 0.35f, toAlpha = 1.0f, durationMs = 600L)
            }
        }
    }

    private fun startPulseAnimator(
        target: View,
        fromAlpha: Float,
        toAlpha: Float,
        durationMs: Long
    ) {
        glowAnimator = ObjectAnimator.ofFloat(target, View.ALPHA, fromAlpha, toAlpha).apply {
            duration = durationMs
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopGlowAnimation() {
        glowAnimator?.cancel()
        glowAnimator = null
    }

    private fun renderAccessibilityDot(connected: Boolean) {
        padStatusDot?.setBackgroundResource(
            if (connected) R.drawable.bg_status_dot_ok else R.drawable.bg_status_dot_off
        )
    }

    private fun setPadTemporarilyHidden(hidden: Boolean) {
        rootView?.visibility = if (hidden || padHiddenByLock) View.INVISIBLE else View.VISIBLE
    }

    /** Koala-locked pad: hide outside Koala, reappear on return (debounced by caller). */
    private fun applyPadLockVisibility(foregroundPackage: String?) {
        val state = instructionsPadController?.state?.value ?: InstructionsPadState.Idle
        val show = PadVisibilityPolicy.shouldShow(
            lockToKoala = padPrefs.lockPadToKoala,
            foregroundPackage = foregroundPackage,
            state = state
        )
        padHiddenByLock = !show
        if (!isAutoReloading && calibrationController?.isShowing != true) {
            rootView?.visibility = if (show) View.VISIBLE else View.INVISIBLE
        }
        if (!show) {
            padMenuController?.dismiss()
            padErrorController?.dismissPopup()
        }
    }

    /** Bring Koala forward so READY reload works even if tapped from another app/screen. */
    private suspend fun ensureKoalaForeground(timeoutMs: Long = 3_000L): Boolean {
        if (MacroExecutionBridge.isKoalaForeground()) return true
        val launch = packageManager.getLaunchIntentForPackage(
            com.koalamacrobar.sync.KoalaReloadConstants.KOALA_PACKAGE_NAME
        ) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(launch) }.getOrElse { return false }
        var waited = 0L
        while (waited <= timeoutMs) {
            delay(150L); waited += 150L
            if (MacroExecutionBridge.isKoalaForeground()) return true
        }
        return MacroExecutionBridge.isKoalaForeground()
    }

    // ---- Pad sync & reload bridges ------------------------------------------------------

    private suspend fun awaitKoalaSongSync(onPhase: (String) -> Unit): AwaitSyncResult {
        if (KoalaSyncManager.isBusy) {
            return AwaitSyncResult.Failed("Another Koala Sync operation is already running.")
        }

        val outcomeDeferred = CompletableDeferred<KoalaSyncOutcomeEvent>()
        val eventCollector = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            KoalaSyncManager.outcomeEvents.collect { event ->
                if (!outcomeDeferred.isCompleted) {
                    outcomeDeferred.complete(event)
                }
            }
        }
        val progressCollector = serviceScope.launch {
            KoalaSyncManager.uiState.collectLatest { syncState ->
                if (syncState.isSyncing) {
                    syncState.progressDetail?.let(onPhase)
                }
            }
        }

        padOwnsCurrentSync = true
        try {
            when (val startResult = KoalaSyncManager.startSongSync(this)) {
                KoalaSyncStartResult.AlreadyRunning -> {
                    return AwaitSyncResult.Failed("Another Koala Sync operation is already running.")
                }
                is KoalaSyncStartResult.Blocked -> {
                    return AwaitSyncResult.Blocked(
                        title = startResult.blocked.title,
                        message = startResult.blocked.message,
                        focusDriveAuth = startResult.blocked.reason.focusDriveAuth
                    )
                }
                KoalaSyncStartResult.Started -> {
                    return when (val event = outcomeDeferred.await()) {
                        is KoalaSyncOutcomeEvent.Completed -> AwaitSyncResult.Completed(event)
                        is KoalaSyncOutcomeEvent.Error -> AwaitSyncResult.Failed(event.message)
                        is KoalaSyncOutcomeEvent.Blocked -> AwaitSyncResult.Blocked(
                            title = event.blocked.title,
                            message = event.blocked.message,
                            focusDriveAuth = event.blocked.reason.focusDriveAuth
                        )
                    }
                }
            }
        } finally {
            padOwnsCurrentSync = false
            eventCollector.cancel()
            progressCollector.cancel()
        }
    }

    private suspend fun runPadPreRecordSync(onPhase: (String) -> Unit): PadSyncOutcome {
        return when (val result = awaitKoalaSongSync(onPhase)) {
            is AwaitSyncResult.Completed -> PadSyncOutcome.Succeeded
            is AwaitSyncResult.Blocked -> PadSyncOutcome.Blocked(
                title = result.title,
                message = result.message,
                focusDriveAuth = result.focusDriveAuth
            )
            is AwaitSyncResult.Failed -> PadSyncOutcome.Failed(result.message)
        }
    }

    private suspend fun runPadReadySyncAndReload(
        onPhase: (String, Boolean) -> Unit
    ): PadReadySyncOutcome {
        val syncResult = awaitKoalaSongSync { phase -> onPhase(phase, false) }
        val completedEvent = when (syncResult) {
            is AwaitSyncResult.Completed -> syncResult.event
            is AwaitSyncResult.Blocked -> {
                return PadReadySyncOutcome.Blocked(
                    title = syncResult.title,
                    message = syncResult.message,
                    focusDriveAuth = syncResult.focusDriveAuth
                )
            }
            is AwaitSyncResult.Failed -> {
                return PadReadySyncOutcome.Failed(
                    message = syncResult.message,
                    isReloadOnlyFailure = false
                )
            }
        }

        // Wait briefly if ExploreForegroundService is still winding down from onStopExplorePolling().
        var waitTicks = 0
        while (ExploreSessionManager.isRunning.value && waitTicks < 8) {
            delay(50L)
            waitTicks++
        }

        val folderKey = koalaSyncPrefs.loadGrant()?.folderKey
        val trackedRecords = if (folderKey != null) koalaSyncPrefs.records(folderKey) else emptyList()
        val conflictingAutomation = voiceAskCoordinator?.isActive == true ||
            MacroExecutionBridge.runState.value is MacroRunState.Running

        if (koalaSyncPrefs.autoReloadAfterSync) {
            ensureKoalaForeground()
        }
        val decision = KoalaAutoReloadPlanner.decide(
            report = completedEvent.report,
            autoReloadEnabled = koalaSyncPrefs.autoReloadAfterSync,
            isKoalaForeground = MacroExecutionBridge.isKoalaForeground(),
            isAccessibilityConnected = MacroExecutionBridge.isConnected(),
            forceAttempt = false,
            isConflictingAutomationActive = conflictingAutomation,
            syncedRecords = trackedRecords
        )

        val openSyncLog = { openDashboard(MainActivity.SECTION_KOALA_SYNC) }
        return when (decision) {
            is AutoReloadDecision.Skip -> {
                if (decision.reason == com.koalamacrobar.sync.AutoReloadSkipReason.KOALA_NOT_FOREGROUND ||
                    decision.reason == com.koalamacrobar.sync.AutoReloadSkipReason.ACCESSIBILITY_NOT_CONNECTED
                ) {
                    val failureMessage = "Sync done, reload failed (step=foreground): ${decision.detail}. " +
                        "Open Koala and tap the pad again, or load the song manually."
                    KoalaSyncManager.appendLog(this, failureMessage)
                    return PadReadySyncOutcome.Failed(
                        message = failureMessage,
                        isReloadOnlyFailure = true
                    )
                }
                if (calibrationController?.isShowing != true) {
                    syncStatusController?.showResult(
                        summary = completedEvent.overlaySummary,
                        hasItemFailures = completedEvent.hasItemFailures,
                        onTapOpenLog = openSyncLog,
                        brief = !completedEvent.hasItemFailures
                    )
                }
                PadReadySyncOutcome.Succeeded(completedEvent.overlaySummary)
            }
            is AutoReloadDecision.Reload -> {
                onPhase("Reloading ${decision.plan.targetDisplayName} in Koala…", true)
                isAutoReloading = true
                try {
                    setPadTemporarilyHidden(true)
                    syncStatusController?.setTemporarilyHidden(true)
                    delay(80L)

                    val runner = KoalaSongReloadRunner(
                        driver = AccessibilityKoalaUiDriver(windowManager),
                        log = { line -> KoalaSyncManager.appendLog(this, line) }
                    )
                    val reloadResult = runner.reload(plan = decision.plan, report = completedEvent.report)
                    val formatted = KoalaAutoReloadPlanner.formatReloadOverlayMessage(
                        syncOverlaySummary = completedEvent.overlaySummary,
                        result = reloadResult
                    )
                    when (reloadResult) {
                        is KoalaReloadResult.Succeeded -> {
                            syncStatusController?.showResult(
                                summary = formatted,
                                hasItemFailures = completedEvent.hasItemFailures,
                                onTapOpenLog = openSyncLog,
                                brief = !completedEvent.hasItemFailures
                            )
                            PadReadySyncOutcome.Succeeded(formatted)
                        }
                        is KoalaReloadResult.NeedsUserConfirmation -> {
                            syncStatusController?.showReloadConfirmation(
                                message = formatted,
                                onTapOpenLog = openSyncLog
                            )
                            PadReadySyncOutcome.NeedsUserConfirmation(formatted)
                        }
                        is KoalaReloadResult.Failed -> {
                            PadReadySyncOutcome.Failed(
                                message = formatted,
                                isReloadOnlyFailure = true
                            )
                        }
                        is KoalaReloadResult.Cancelled -> {
                            syncStatusController?.showResult(
                                summary = formatted,
                                hasItemFailures = completedEvent.hasItemFailures,
                                onTapOpenLog = openSyncLog,
                                brief = !completedEvent.hasItemFailures
                            )
                            PadReadySyncOutcome.Succeeded(formatted)
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        isAutoReloading = false
                        setPadTemporarilyHidden(false)
                    }
                }
            }
        }
    }

    // ---- Long-press menu actions --------------------------------------------------------

    private fun openLongPressMenu() {
        padErrorController?.dismissPopup()
        val padState = instructionsPadController?.state?.value ?: InstructionsPadState.Idle
        val visibleMacros = pillPrefs.currentVisibility().visibleMacros(repository.currentConfig.macros)
        padMenuController?.show(
            stateSummary = describePadStateForMenu(padState),
            isExploreRunning = ExploreSessionManager.isRunning.value,
            autoReloadEnabled = koalaSyncPrefs.autoReloadAfterSync,
            semiTransparentIdle = padPrefs.semiTransparentIdle,
            visibleMacros = visibleMacros
        )
    }

    private fun describePadStateForMenu(state: InstructionsPadState): String {
        val base = when (state) {
            is InstructionsPadState.Idle -> "State: IDEA (Idle)"
            is InstructionsPadState.SyncingBeforeRecord -> "State: Syncing before recording…"
            is InstructionsPadState.Recording ->
                "State: Recording (${VoiceAskJsonCodec.formatDuration(state.elapsedMs)})"
            is InstructionsPadState.Uploading -> "State: Uploading instructions…"
            is InstructionsPadState.Working -> "State: Mark Working (polling Drive)"
            is InstructionsPadState.Ready -> "State: Ready — tap pad to sync & reload"
            is InstructionsPadState.SyncingAndReloading -> "State: Syncing & reloading Koala…"
            is InstructionsPadState.Error -> if (state.uploadStillCounts) {
                "State: Wake ping failed (upload OK)"
            } else {
                "State: Error (tap pad for detail/retry)"
            }
        }
        return if (ExploreSessionManager.isRunning.value) "$base • Explore active" else base
    }

    private fun resolveActiveKoalaSongName(): String? {
        val folderKey = koalaSyncPrefs.loadGrant()?.folderKey ?: return null
        val synced = koalaSyncPrefs.records(folderKey)
        KoalaAutoReloadPlanner.selectTargetSong(
            updatedItems = emptyList(),
            fallbackSyncedRecords = synced
        )?.first?.let { return it }
        return koalaSyncPrefs.instructionRecords(folderKey)
            .maxByOrNull { it.uploadedAtMs }
            ?.songName
    }

    private fun handleExploreToggleFromMenu() {
        if (ExploreSessionManager.isRunning.value) {
            ExploreForegroundService.stop(this)
            return
        }
        if (!checkExplorePrerequisites()) return
        ExploreForegroundService.start(this)
    }

    private fun handleGlobalStop() {
        cancelAutoReload()
        instructionsPadController?.stopAll()
        voiceAskCoordinator?.cancel()
        MacroExecutionBridge.stopMacro()
        ExploreForegroundService.stop(this)
        padErrorController?.dismissPopup()
        Toast.makeText(this, "Stopped active tasks.", Toast.LENGTH_SHORT).show()
    }

    private fun toggleAutoReloadSetting() {
        val next = !koalaSyncPrefs.autoReloadAfterSync
        koalaSyncPrefs.autoReloadAfterSync = next
        Toast.makeText(
            this,
            if (next) "Auto-reload in Koala: ON" else "Auto-reload in Koala: OFF",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun toggleIdleTransparencySetting() {
        val next = !padPrefs.semiTransparentIdle
        padPrefs.semiTransparentIdle = next
        renderPadState(instructionsPadController?.state?.value ?: InstructionsPadState.Idle)
        Toast.makeText(
            this,
            if (next) "Pad is now semi-transparent when idle." else "Pad is now solid when idle.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun resetPadPositionToDefault() {
        padPrefs.clearPosition()
        val view = rootView ?: return
        val params = layoutParams ?: return
        val bounds = windowManager.currentWindowMetrics.bounds
        val defaultRect = PadGeometry.defaultRect(
            screenWidth = bounds.width(),
            screenHeight = bounds.height(),
            density = resources.displayMetrics.density
        )
        params.x = defaultRect.x
        params.y = defaultRect.y
        params.width = defaultRect.width
        params.height = defaultRect.height
        runCatching { windowManager.updateViewLayout(view, params) }
        Toast.makeText(this, "Pad snapped back to Bank A top-left.", Toast.LENGTH_SHORT).show()
    }

    // ---- Existing macro / Voice ASK / manual sync / calibration helpers -----------------

    private fun triggerMacro(macro: MacroDefinition) {
        if (ExploreSessionManager.isRunning.value) {
            Toast.makeText(
                this,
                "Explore Mode is active — tap STOP to end it first.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val result = MacroExecutionBridge.runMacro(macro, repository.currentConfig)
        result.onFailure { error ->
            Toast.makeText(
                this,
                error.message ?: "Unable to run macro",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun handleAskButtonClick() {
        if (explorePrefs.legacyAskOpensMuse) {
            if (!checkExplorePrerequisites()) return
            ExploreForegroundService.startAsk(this)
            return
        }
        ensureVoiceAskCoordinator().openAndStartRecording()
    }

    private fun ensureVoiceAskCoordinator(): VoiceAskCoordinator {
        val existing = voiceAskCoordinator
        if (existing != null) return existing

        val overlay = VoiceAskOverlayController(
            context = this,
            windowManager = windowManager,
            onStopAndSend = { voiceAskCoordinator?.stopAndSend() },
            onRetry = { voiceAskCoordinator?.retry() },
            onRequestMicPermission = {
                MainActivity.launchMicPermissionRequest(this, forInstructionsPad = false)
            },
            onOpenSetup = { openDashboard() },
            onCancel = { voiceAskCoordinator?.cancel() }
        )
        voiceAskOverlayController = overlay

        val appVersion = UpdateReleaseParser.formatInstalledVersion(
            versionName = BuildConfig.VERSION_NAME,
            buildNumber = BuildConfig.BUILD_NUMBER,
            commitSha = BuildConfig.COMMIT_SHA
        )
        val voiceAskDriveClient = GoogleDriveBridgeClient(
            tokenProvider = driveAuthManager,
            retryPolicy = DriveRetryPolicy(
                maxAttempts = 3,
                initialBackoffMs = 1_000L,
                maxBackoffMs = 3_000L,
                jitterRatio = 0.1
            ),
            httpClient = GoogleDriveBridgeClient.defaultHttpClient().newBuilder()
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
        )
        val uploader = VoiceAskUploader(
            drive = voiceAskDriveClient,
            screenshotCapture = { outputFile ->
                if (MacroExecutionBridge.isConnected()) {
                    MacroExecutionBridge.captureScreenshot(outputFile)
                } else {
                    Result.failure(IllegalStateException("Accessibility service is not connected."))
                }
            },
            tempDir = File(cacheDir, "voice_ask_screenshots"),
            appVersion = appVersion
        )

        val coordinator = VoiceAskCoordinator(
            scope = serviceScope,
            recorder = AndroidVoiceRecorder(this),
            uploader = uploader,
            storageDir = File(filesDir, "voice_ask"),
            hasMicPermission = {
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            },
            isDriveConfigured = { driveAuthManager.isSignedInWithRequiredScopes() },
            getBridgeFolderId = { explorePrefs.bridgeFolderId },
            onAcquireMicForeground = { startAsForeground(includeMicrophone = true) },
            onReleaseMicForeground = {
                if (isMicForegroundActive && !isDestroying) {
                    startAsForeground(includeMicrophone = false)
                }
            },
            onBeforeScreenshot = {
                withContext(Dispatchers.Main.immediate) {
                    voiceAskOverlayController?.setTemporarilyHidden(true)
                    setPadTemporarilyHidden(true)
                    delay(80L)
                }
            },
            onAfterScreenshot = {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    voiceAskOverlayController?.setTemporarilyHidden(false)
                    setPadTemporarilyHidden(false)
                }
            },
            onUploadConfirmed = { result ->
                if (MacroExecutionBridge.isConnected()) {
                    ExploreForegroundService.startPreparedSession(
                        context = this,
                        sessionFolder = result.sessionFolder,
                        initialStepAlreadyUploaded = result.screenshotUploaded,
                        screenWidth = result.screenWidth,
                        screenHeight = result.screenHeight,
                        origin = ExploreSessionOrigin.VOICE_ASK
                    )
                }
            },
            onStatusLog = { summary ->
                explorePrefs.lastVoiceAskSummary = summary
            }
        )
        voiceAskCoordinator = coordinator

        voiceAskStateJob?.cancel()
        voiceAskStateJob = serviceScope.launch {
            coordinator.state.collectLatest { panelState ->
                voiceAskOverlayController?.render(panelState)
            }
        }
        return coordinator
    }

    private fun teardownVoiceAsk() {
        voiceAskStateJob?.cancel()
        voiceAskStateJob = null
        voiceAskCoordinator?.destroy()
        voiceAskCoordinator = null
        voiceAskOverlayController?.dismiss()
        voiceAskOverlayController = null
    }

    private fun handleSyncButtonClick(forceReload: Boolean = false) {
        if (KoalaSyncManager.isBusy || isAutoReloading) return
        trackingOverlaySync = true
        pendingForceReload = forceReload
        when (val result = KoalaSyncManager.startSongSync(this)) {
            KoalaSyncStartResult.AlreadyRunning -> {
                trackingOverlaySync = false
                pendingForceReload = false
            }
            KoalaSyncStartResult.Started -> {
                if (trackingOverlaySync &&
                    KoalaSyncManager.uiState.value.isSyncing &&
                    calibrationController?.isShowing != true
                ) {
                    val label = if (forceReload) {
                        "Syncing + forcing Koala reload…"
                    } else {
                        KoalaSyncManager.uiState.value.progressDetail ?: "Syncing songs from Drive…"
                    }
                    syncStatusController?.showSyncing(label)
                }
            }
            is KoalaSyncStartResult.Blocked -> {
                trackingOverlaySync = false
                pendingForceReload = false
                val focus = if (result.blocked.reason.focusDriveAuth) {
                    MainActivity.SECTION_DRIVE_AUTH
                } else {
                    MainActivity.SECTION_KOALA_SYNC
                }
                syncStatusController?.showBlocked(
                    title = result.blocked.title,
                    message = result.blocked.message,
                    onOpenMacroBar = { openDashboard(focus) }
                )
            }
        }
    }

    private fun handleOverlaySyncCompleted(
        event: KoalaSyncOutcomeEvent.Completed,
        forceReload: Boolean,
        canShowOverlay: Boolean,
        showSkipBanner: Boolean
    ) {
        val folderKey = koalaSyncPrefs.loadGrant()?.folderKey
        val trackedRecords = if (folderKey != null) koalaSyncPrefs.records(folderKey) else emptyList()
        val conflictingAutomation = ExploreSessionManager.isRunning.value ||
            voiceAskCoordinator?.isActive == true ||
            MacroExecutionBridge.runState.value is MacroRunState.Running

        val decision = KoalaAutoReloadPlanner.decide(
            report = event.report,
            autoReloadEnabled = koalaSyncPrefs.autoReloadAfterSync,
            isKoalaForeground = MacroExecutionBridge.isKoalaForeground(),
            isAccessibilityConnected = MacroExecutionBridge.isConnected(),
            forceAttempt = forceReload,
            isConflictingAutomationActive = conflictingAutomation,
            syncedRecords = trackedRecords
        )

        when (decision) {
            is AutoReloadDecision.Skip -> {
                if (forceReload) {
                    KoalaSyncManager.appendLog(this, "Auto-reload skipped (forced): ${decision.detail}")
                }
                if (showSkipBanner && canShowOverlay) {
                    val summary = if (forceReload) {
                        "${event.overlaySummary} • Reload skipped: ${decision.detail}"
                    } else {
                        event.overlaySummary
                    }
                    syncStatusController?.showResult(
                        summary = summary,
                        hasItemFailures = event.hasItemFailures,
                        onTapOpenLog = { openDashboard(MainActivity.SECTION_KOALA_SYNC) }
                    )
                }
            }
            is AutoReloadDecision.Reload -> {
                if (!canShowOverlay || isAutoReloading) return
                startPostSyncAutoReload(
                    event = event,
                    plan = decision.plan
                )
            }
        }
    }

    private fun startPostSyncAutoReload(
        event: KoalaSyncOutcomeEvent.Completed,
        plan: AutoReloadPlan
    ) {
        autoReloadJob?.cancel()
        isAutoReloading = true
        autoReloadJob = serviceScope.launch {
            var terminalOverlayShown = false
            try {
                setPadTemporarilyHidden(true)
                syncStatusController?.setTemporarilyHidden(true)
                delay(80L)

                val runner = KoalaSongReloadRunner(
                    driver = AccessibilityKoalaUiDriver(windowManager),
                    log = { line -> KoalaSyncManager.appendLog(this@FloatingOverlayService, line) }
                )
                val reloadResult = runner.reload(plan = plan, report = event.report)
                if (calibrationController?.isShowing == true || isDestroying) {
                    return@launch
                }

                val formatted = KoalaAutoReloadPlanner.formatReloadOverlayMessage(
                    syncOverlaySummary = event.overlaySummary,
                    result = reloadResult
                )
                val openSyncLog = { openDashboard(MainActivity.SECTION_KOALA_SYNC) }

                when (reloadResult) {
                    is KoalaReloadResult.Succeeded -> {
                        terminalOverlayShown = true
                        syncStatusController?.showResult(
                            summary = formatted,
                            hasItemFailures = event.hasItemFailures,
                            onTapOpenLog = openSyncLog
                        )
                    }
                    is KoalaReloadResult.NeedsUserConfirmation -> {
                        terminalOverlayShown = true
                        syncStatusController?.showReloadConfirmation(
                            message = formatted,
                            onTapOpenLog = openSyncLog
                        )
                    }
                    is KoalaReloadResult.Failed -> {
                        terminalOverlayShown = true
                        syncStatusController?.showReloadFailed(
                            message = formatted,
                            onTapOpenLog = openSyncLog
                        )
                    }
                    is KoalaReloadResult.Cancelled -> {
                        terminalOverlayShown = true
                        syncStatusController?.showResult(
                            summary = formatted,
                            hasItemFailures = event.hasItemFailures,
                            onTapOpenLog = openSyncLog
                        )
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (!terminalOverlayShown) {
                        syncStatusController?.dismiss()
                    }
                    isAutoReloading = false
                    autoReloadJob = null
                    setPadTemporarilyHidden(false)
                }
            }
        }
    }

    private fun cancelAutoReload() {
        pendingForceReload = false
        isAutoReloading = false
        autoReloadJob?.cancel()
        autoReloadJob = null
    }

    private fun checkExplorePrerequisites(): Boolean {
        if (ExploreSessionManager.isRunning.value) {
            Toast.makeText(
                this,
                "Explore Mode is running — tap STOP to end.",
                Toast.LENGTH_SHORT
            ).show()
            return false
        }
        if (!MacroExecutionBridge.isConnected()) {
            Toast.makeText(
                this,
                "Enable Koala Macro Bar Runner in Accessibility Settings first.",
                Toast.LENGTH_LONG
            ).show()
            openDashboard()
            return false
        }
        if (!driveAuthManager.isSignedInWithRequiredScopes() || explorePrefs.bridgeFolderId.isNullOrBlank()) {
            Toast.makeText(
                this,
                "Configure Google Drive & 'Agent Bridge' folder in the dashboard first.",
                Toast.LENGTH_LONG
            ).show()
            openDashboard()
            return false
        }
        return true
    }

    private fun openDashboard(focusSection: String? = null) {
        startActivity(MainActivity.createOpenIntent(this, focusSection))
    }

    private fun openCalibrationMode() {
        if (calibrationController?.isShowing == true) return
        cancelAutoReload()
        instructionsPadController?.stopAll()
        voiceAskCoordinator?.cancel()
        MacroExecutionBridge.stopMacro()
        ExploreForegroundService.stop(this)
        trackingOverlaySync = false
        padMenuController?.dismiss()
        padErrorController?.dismissPopup()
        syncStatusController?.dismiss()
        rootView?.visibility = View.GONE

        val controller = CalibrationOverlayController(
            context = this,
            windowManager = windowManager,
            repository = repository
        ) {
            calibrationController = null
            applyPadLockVisibility(MacroExecutionBridge.foregroundPackage.value)
        }
        calibrationController = controller
        controller.show()
    }

    private fun removeOverlayView() {
        stopGlowAnimation()
        rootView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        rootView = null
        padRootContainer = null
        padGlowRing = null
        padStatusDot = null
        padTopBadge = null
        padWaveformView = null
        padLabelView = null
        padLightbulbView = null
        layoutParams = null
    }

    private fun stopEverythingAndSelf() {
        isDestroying = true
        padLockJob?.cancel()
        padLockJob = null
        stopGlowAnimation()
        cancelAutoReload()
        instructionsPadController?.stopAll()
        instructionsPadController?.destroy()
        instructionsPadController = null
        teardownVoiceAsk()
        MacroExecutionBridge.stopMacro()
        ExploreForegroundService.stop(this)
        padMenuController?.dismiss()
        padMenuController = null
        textInstructionController?.dismiss()
        textInstructionController = null
        padErrorController?.dismissPopup()
        padErrorController = null
        calibrationController?.dismiss()
        calibrationController = null
        syncStatusController?.dismiss()
        syncStatusController = null
        removeOverlayView()
        _isRunning.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildDeviceLabel(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val release = Build.VERSION.RELEASE?.trim().orEmpty()
        val name = when {
            manufacturer.isNotEmpty() && model.startsWith(manufacturer, ignoreCase = true) -> model
            manufacturer.isNotEmpty() && model.isNotEmpty() -> "$manufacturer $model"
            model.isNotEmpty() -> model
            else -> "Android"
        }
        return if (release.isNotEmpty()) "$name (Android $release)" else name
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.koalamacrobar.action.START"
        const val ACTION_STOP = "com.koalamacrobar.action.STOP"
        const val ACTION_START_CALIBRATION = "com.koalamacrobar.action.START_CALIBRATION"
        const val ACTION_RELOAD_MACROS = "com.koalamacrobar.action.RELOAD_MACROS"
        const val ACTION_START_VOICE_ASK = "com.koalamacrobar.action.START_VOICE_ASK"
        const val ACTION_VOICE_ASK_MIC_DENIED = "com.koalamacrobar.action.VOICE_ASK_MIC_DENIED"
        const val ACTION_PAD_MIC_GRANTED = "com.koalamacrobar.action.PAD_MIC_GRANTED"
        const val ACTION_PAD_MIC_DENIED = "com.koalamacrobar.action.PAD_MIC_DENIED"
        const val ACTION_REFRESH_PAD_VISIBILITY = "com.koalamacrobar.action.REFRESH_PAD_VISIBILITY"
        private const val EXTRA_PERMANENTLY_DENIED = "extra_permanently_denied"

        private const val APPROVAL_POLL_INTERVAL_MS = 10_000L
        private const val PAD_LOCK_DEBOUNCE_MS = 400L
        private const val CHANNEL_ID = "koala_macro_bar_overlay"
        private const val NOTIFICATION_ID = 1042

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java)
                .setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java)
                .setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun startCalibration(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java)
                .setAction(ACTION_START_CALIBRATION)
            context.startForegroundService(intent)
        }

        fun reloadMacros(context: Context) {
            if (_isRunning.value) {
                val intent = Intent(context, FloatingOverlayService::class.java)
                    .setAction(ACTION_RELOAD_MACROS)
                context.startService(intent)
            }
        }

        fun refreshPadVisibility(context: Context) {
            if (_isRunning.value) {
                val intent = Intent(context, FloatingOverlayService::class.java)
                    .setAction(ACTION_REFRESH_PAD_VISIBILITY)
                context.startService(intent)
            }
        }

        fun startVoiceAsk(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java)
                .setAction(ACTION_START_VOICE_ASK)
            if (_isRunning.value) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        }

        fun notifyVoiceAskMicDenied(context: Context, permanentlyDenied: Boolean) {
            if (_isRunning.value) {
                val intent = Intent(context, FloatingOverlayService::class.java)
                    .setAction(ACTION_VOICE_ASK_MIC_DENIED)
                    .putExtra(EXTRA_PERMANENTLY_DENIED, permanentlyDenied)
                context.startService(intent)
            }
        }

        fun notifyPadMicPermissionGranted(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java)
                .setAction(ACTION_PAD_MIC_GRANTED)
            if (_isRunning.value) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        }

        fun notifyPadMicPermissionDenied(context: Context, permanentlyDenied: Boolean) {
            if (_isRunning.value) {
                val intent = Intent(context, FloatingOverlayService::class.java)
                    .setAction(ACTION_PAD_MIC_DENIED)
                    .putExtra(EXTRA_PERMANENTLY_DENIED, permanentlyDenied)
                context.startService(intent)
            }
        }
    }
}

package com.koalamacrobar.overlay

import android.Manifest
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
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.koalamacrobar.BuildConfig
import com.koalamacrobar.MainActivity
import com.koalamacrobar.R
import com.koalamacrobar.data.MacroConfig
import com.koalamacrobar.data.MacroDefinition
import com.koalamacrobar.data.MacroRepository
import com.koalamacrobar.explore.AndroidVoiceRecorder
import com.koalamacrobar.explore.DriveAuthManager
import com.koalamacrobar.explore.DriveRetryPolicy
import com.koalamacrobar.explore.ExploreForegroundService
import com.koalamacrobar.explore.ExplorePreferences
import com.koalamacrobar.explore.ExploreSessionManager
import com.koalamacrobar.explore.ExploreState
import com.koalamacrobar.explore.GoogleDriveBridgeClient
import com.koalamacrobar.explore.VoiceAskCoordinator
import com.koalamacrobar.explore.VoiceAskPanelState
import com.koalamacrobar.explore.VoiceAskUploader
import com.koalamacrobar.service.AccessibilityKoalaUiDriver
import com.koalamacrobar.service.MacroExecutionBridge
import com.koalamacrobar.service.MacroRunState
import com.koalamacrobar.sync.AutoReloadDecision
import com.koalamacrobar.sync.AutoReloadPlan
import com.koalamacrobar.sync.KoalaAutoReloadPlanner
import com.koalamacrobar.sync.KoalaReloadResult
import com.koalamacrobar.sync.KoalaSongReloadRunner
import com.koalamacrobar.sync.KoalaSyncManager
import com.koalamacrobar.sync.KoalaSyncOutcomeEvent
import com.koalamacrobar.sync.KoalaSyncPreferences
import com.koalamacrobar.sync.KoalaSyncStartResult
import com.koalamacrobar.sync.KoalaSyncUiState
import com.koalamacrobar.update.UpdateReleaseParser
import kotlinx.coroutines.CoroutineScope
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

    private lateinit var windowManager: WindowManager
    private lateinit var repository: MacroRepository
    private lateinit var explorePrefs: ExplorePreferences
    private lateinit var driveAuthManager: DriveAuthManager
    private lateinit var pillPrefs: PillPreferences
    private lateinit var koalaSyncPrefs: KoalaSyncPreferences

    private var rootView: View? = null
    private var pillContainer: View? = null
    private var minimizedBubble: View? = null
    private var macroButtonsScroll: View? = null
    private var macroButtonsContainer: LinearLayout? = null
    private var statusBadge: TextView? = null
    private var askButton: Button? = null
    private var syncButton: Button? = null
    private var exploreButton: Button? = null
    private var stopButton: Button? = null
    private var calibrateButton: View? = null
    private var minimizeButton: View? = null
    private var accessibilityDot: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var isMinimized: Boolean = false
    private var isMicForegroundActive: Boolean = false
    private var isDestroying: Boolean = false
    private var calibrationController: CalibrationOverlayController? = null
    private var syncStatusController: SyncStatusOverlayController? = null
    private var trackingOverlaySync: Boolean = false
    private var pendingForceReload: Boolean = false
    private var autoReloadJob: Job? = null
    private var isAutoReloading: Boolean = false
    private var voiceAskOverlayController: VoiceAskOverlayController? = null
    private var voiceAskCoordinator: VoiceAskCoordinator? = null
    private var voiceAskStateJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        repository = MacroRepository.getInstance(this)
        explorePrefs = ExplorePreferences(this)
        driveAuthManager = DriveAuthManager(this, explorePrefs)
        pillPrefs = PillPreferences(this)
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
            attachFloatingPill()
            observeFlows()
        }

        when (action) {
            ACTION_START_CALIBRATION -> openCalibrationMode()
            ACTION_RELOAD_MACROS -> {
                repository.reload()
                applyOptionalButtonVisibility(pillPrefs.currentVisibility())
                renderMacroButtons(repository.currentConfig, MacroExecutionBridge.runState.value)
            }
            ACTION_START_VOICE_ASK -> {
                ensureVoiceAskCoordinator().openAndStartRecording()
            }
            ACTION_VOICE_ASK_MIC_DENIED -> {
                val permanentlyDenied = intent?.getBooleanExtra(EXTRA_PERMANENTLY_DENIED, false) ?: false
                ensureVoiceAskCoordinator().notifyMicPermissionDenied(permanentlyDenied)
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isDestroying = true
        cancelAutoReload()
        teardownVoiceAsk()
        calibrationController?.dismiss()
        calibrationController = null
        syncStatusController?.dismiss()
        syncStatusController = null
        removeOverlayView()
        _isRunning.value = false
        serviceScope.cancel()
        super.onDestroy()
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

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun attachFloatingPill() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_macro_pill, null)

        pillContainer = view.findViewById(R.id.pillExpandedContainer)
        minimizedBubble = view.findViewById(R.id.pillMinimizedBubble)
        macroButtonsScroll = view.findViewById(R.id.macroButtonsScroll)
        macroButtonsContainer = view.findViewById(R.id.macroButtonsContainer)
        statusBadge = view.findViewById(R.id.tvPillStatus)
        askButton = view.findViewById(R.id.btnPillAsk)
        syncButton = view.findViewById(R.id.btnPillSync)
        exploreButton = view.findViewById(R.id.btnPillExplore)
        stopButton = view.findViewById(R.id.btnPillStop)
        calibrateButton = view.findViewById(R.id.btnPillCalibrate)
        minimizeButton = view.findViewById(R.id.btnPillMinimize)
        accessibilityDot = view.findViewById(R.id.viewA11yDot)
        syncStatusController = SyncStatusOverlayController(
            context = this,
            windowManager = windowManager,
            scope = serviceScope,
            isExploreBannerShowing = { ExploreSessionManager.isRunning.value }
        )

        val density = resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (12f * density).roundToInt()
            y = (180f * density).roundToInt()
        }

        val dragHandle = view.findViewById<View>(R.id.pillDragHandle)
        attachDragListener(dragHandle, view, params, onClick = null)

        minimizedBubble?.let { bubble ->
            attachDragListener(bubble, view, params) {
                setMinimized(false)
            }
        }

        minimizeButton?.setOnClickListener {
            setMinimized(true)
        }

        calibrateButton?.setOnClickListener {
            openCalibrationMode()
        }

        askButton?.setOnClickListener {
            handleAskButtonClick()
        }

        syncButton?.setOnClickListener {
            handleSyncButtonClick(forceReload = false)
        }

        syncButton?.setOnLongClickListener {
            handleSyncButtonClick(forceReload = true)
            true
        }

        exploreButton?.setOnClickListener {
            handleExploreButtonClick()
        }

        stopButton?.setOnClickListener {
            cancelAutoReload()
            voiceAskCoordinator?.cancel()
            MacroExecutionBridge.stopMacro()
            ExploreForegroundService.stop(this)
        }

        applyOptionalButtonVisibility(pillPrefs.currentVisibility())

        windowManager.addView(view, params)
        rootView = view
        layoutParams = params

        renderMacroButtons(repository.currentConfig, MacroExecutionBridge.runState.value)
        renderSyncControls(KoalaSyncManager.uiState.value)
        renderStatusControls(
            MacroExecutionBridge.runState.value,
            ExploreSessionManager.state.value,
            KoalaSyncManager.uiState.value
        )
        renderAccessibilityDot(MacroExecutionBridge.serviceConnected.value)
    }

    private fun observeFlows() {
        serviceScope.launch {
            repository.configFlow.collectLatest { config ->
                renderMacroButtons(config, MacroExecutionBridge.runState.value)
            }
        }

        serviceScope.launch {
            MacroExecutionBridge.runState.collectLatest { state ->
                renderStatusControls(state, ExploreSessionManager.state.value, KoalaSyncManager.uiState.value)
                renderMacroButtons(repository.currentConfig, state)
            }
        }

        serviceScope.launch {
            ExploreSessionManager.state.collectLatest { exploreState ->
                renderStatusControls(MacroExecutionBridge.runState.value, exploreState, KoalaSyncManager.uiState.value)
            }
        }

        serviceScope.launch {
            ExploreSessionManager.isAskLaunching.collectLatest {
                renderStatusControls(
                    MacroExecutionBridge.runState.value,
                    ExploreSessionManager.state.value,
                    KoalaSyncManager.uiState.value
                )
            }
        }

        serviceScope.launch {
            MacroExecutionBridge.serviceConnected.collectLatest { connected ->
                renderAccessibilityDot(connected)
            }
        }

        serviceScope.launch {
            var lastIsSyncing: Boolean? = null
            KoalaSyncManager.uiState.collectLatest { syncState ->
                renderSyncControls(syncState)
                if (lastIsSyncing != syncState.isSyncing) {
                    lastIsSyncing = syncState.isSyncing
                    renderStatusControls(
                        MacroExecutionBridge.runState.value,
                        ExploreSessionManager.state.value,
                        syncState
                    )
                }
                if (trackingOverlaySync && syncState.isSyncing && calibrationController?.isShowing != true) {
                    syncStatusController?.showSyncing(
                        syncState.progressDetail ?: getString(R.string.btn_koala_syncing)
                    )
                }
            }
        }

        serviceScope.launch {
            KoalaSyncManager.outcomeEvents.collect { event ->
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

    private fun applyOptionalButtonVisibility(visibility: PillButtonVisibility) {
        val showCal = visibility.showCalibrate
        val calView = calibrateButton
        val calChanged = calView != null && (calView.visibility == View.VISIBLE) != showCal
        calView?.visibility = if (showCal) View.VISIBLE else View.GONE

        val minimize = minimizeButton
        val lp = minimize?.layoutParams as? LinearLayout.LayoutParams
        if (minimize != null && lp != null) {
            val density = resources.displayMetrics.density
            val targetWidth = if (showCal) {
                (24 * density).roundToInt()
            } else {
                LinearLayout.LayoutParams.MATCH_PARENT
            }
            if (lp.width != targetWidth) {
                lp.width = targetWidth
                minimize.layoutParams = lp
            }
        }

        if (calChanged) {
            refreshOverlayLayout()
        }
    }

    private fun renderMacroButtons(config: MacroConfig, runState: MacroRunState) {
        val container = macroButtonsContainer ?: return
        val scroll = macroButtonsScroll
        container.removeAllViews()

        val visibleMacros = pillPrefs.currentVisibility().visibleMacros(config.macros)
        if (visibleMacros.isEmpty()) {
            val visibilityChanged = scroll != null && scroll.visibility != View.GONE
            scroll?.visibility = View.GONE
            if (visibilityChanged) {
                refreshOverlayLayout()
            }
            return
        }

        val visibilityChanged = scroll != null && scroll.visibility != View.VISIBLE
        scroll?.visibility = View.VISIBLE

        val activeMacroId = (runState as? MacroRunState.Running)?.macroId
        val density = resources.displayMetrics.density

        for (macro in visibleMacros) {
            val isRunningThis = macro.id == activeMacroId
            val button = Button(this).apply {
                text = macro.shortLabel
                contentDescription = macro.name
                isAllCaps = false
                maxLines = 2
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(0xFFF8FAFC.toInt())
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                setPadding(
                    (6 * density).roundToInt(),
                    (8 * density).roundToInt(),
                    (6 * density).roundToInt(),
                    (8 * density).roundToInt()
                )
                setBackgroundResource(
                    if (isRunningThis) R.drawable.bg_macro_btn_running else R.drawable.bg_macro_btn
                )
                setOnClickListener {
                    triggerMacro(macro)
                }
            }

            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (5 * density).roundToInt()
            }
            container.addView(button, lp)
        }

        if (visibilityChanged) {
            refreshOverlayLayout()
        }
    }

    private fun refreshOverlayLayout() {
        val view = rootView
        val params = layoutParams
        if (view != null && params != null) {
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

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
        // New ASK-without-switching flow: record voice prompt right in the overlay while Koala
        // remains foregrounded and visible.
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
            onRequestMicPermission = { MainActivity.launchMicPermissionRequest(this) },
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
                    // Give WindowManager a frame to composite without the recording panel.
                    delay(80L)
                }
            },
            onAfterScreenshot = {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    voiceAskOverlayController?.setTemporarilyHidden(false)
                }
            },
            onUploadConfirmed = { result ->
                if (MacroExecutionBridge.isConnected()) {
                    ExploreForegroundService.startPreparedSession(
                        context = this,
                        sessionFolder = result.sessionFolder,
                        initialStepAlreadyUploaded = result.screenshotUploaded,
                        screenWidth = result.screenWidth,
                        screenHeight = result.screenHeight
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
                renderStatusControls(
                    MacroExecutionBridge.runState.value,
                    ExploreSessionManager.state.value
                )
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
        renderSyncControls(KoalaSyncManager.uiState.value)
        renderStatusControls(
            MacroExecutionBridge.runState.value,
            ExploreSessionManager.state.value,
            KoalaSyncManager.uiState.value
        )
        autoReloadJob = serviceScope.launch {
            var terminalOverlayShown = false
            try {
                // Hide the top-center sync status banner during the brief accessibility tap sequence
                // so it never intercepts Koala's top-right hamburger / LOAD / LOAD SONG touches.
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
                    renderSyncControls(KoalaSyncManager.uiState.value)
                    renderStatusControls(
                        MacroExecutionBridge.runState.value,
                        ExploreSessionManager.state.value,
                        KoalaSyncManager.uiState.value
                    )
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

    private fun handleExploreButtonClick() {
        if (!checkExplorePrerequisites()) return
        ExploreForegroundService.start(this)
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

    private fun renderSyncControls(syncState: KoalaSyncUiState) {
        val sync = syncButton ?: return
        val reloading = isAutoReloading
        when {
            syncState.isSyncing -> {
                sync.text = getString(R.string.pill_btn_syncing)
                sync.setBackgroundResource(R.drawable.bg_sync_btn_running)
                sync.isEnabled = false
                sync.alpha = 1.0f
            }
            reloading -> {
                sync.text = getString(R.string.pill_btn_syncing)
                sync.setBackgroundResource(R.drawable.bg_sync_btn_running)
                sync.isEnabled = false
                sync.alpha = 1.0f
            }
            syncState.isBusy -> {
                sync.text = getString(R.string.pill_btn_sync)
                sync.setBackgroundResource(R.drawable.bg_sync_btn)
                sync.isEnabled = false
                sync.alpha = 0.55f
            }
            else -> {
                sync.text = getString(R.string.pill_btn_sync)
                sync.setBackgroundResource(R.drawable.bg_sync_btn)
                sync.isEnabled = true
                sync.alpha = 1.0f
            }
        }
    }

    private fun renderStatusControls(
        macroState: MacroRunState,
        exploreState: ExploreState,
        syncState: KoalaSyncUiState = KoalaSyncManager.uiState.value
    ) {
        val badge = statusBadge ?: return
        val stop = stopButton ?: return
        val explore = exploreButton
        val ask = askButton

        val askLaunching = ExploreSessionManager.isAskLaunching.value
        val voiceAskActive = voiceAskCoordinator?.isActive == true
        val exploring = exploreState is ExploreState.Running
        ask?.setBackgroundResource(
            if (askLaunching || voiceAskActive) R.drawable.bg_ask_btn_running else R.drawable.bg_ask_btn
        )
        explore?.setBackgroundResource(
            if (exploring && !askLaunching) R.drawable.bg_explore_btn_running else R.drawable.bg_explore_btn
        )

        if (exploring) {
            val runningExplore = exploreState as ExploreState.Running
            badge.visibility = View.VISIBLE
            if (askLaunching) {
                badge.text = "ASK"
                badge.setTextColor(0xFFA5B4FC.toInt())
            } else {
                badge.text = "EXP ${runningExplore.step}"
                badge.setTextColor(0xFF34D399.toInt())
            }
            stop.setBackgroundResource(R.drawable.bg_stop_btn_active)
            stop.alpha = 1.0f
            return
        }

        if (isAutoReloading && macroState !is MacroRunState.Running) {
            badge.visibility = View.VISIBLE
            badge.text = "LOAD"
            badge.setTextColor(0xFF38BDF8.toInt())
            stop.setBackgroundResource(R.drawable.bg_stop_btn_active)
            stop.alpha = 1.0f
            return
        }

        if (syncState.isSyncing && macroState !is MacroRunState.Running) {
            badge.visibility = View.VISIBLE
            badge.text = "SYNC"
            badge.setTextColor(0xFF38BDF8.toInt())
            stop.setBackgroundResource(R.drawable.bg_stop_btn_idle)
            stop.alpha = 0.78f
            return
        }

        when (macroState) {
            is MacroRunState.Idle -> {
                badge.visibility = View.GONE
                stop.setBackgroundResource(R.drawable.bg_stop_btn_idle)
                stop.alpha = 0.78f
            }
            is MacroRunState.Running -> {
                badge.visibility = View.VISIBLE
                badge.text = "${macroState.currentStep}/${macroState.totalSteps}"
                badge.setTextColor(0xFF38BDF8.toInt())
                stop.setBackgroundResource(R.drawable.bg_stop_btn_active)
                stop.alpha = 1.0f
            }
            is MacroRunState.Completed -> {
                badge.visibility = View.VISIBLE
                badge.text = "OK"
                badge.setTextColor(0xFF34D399.toInt())
                stop.setBackgroundResource(R.drawable.bg_stop_btn_idle)
                stop.alpha = 0.78f
            }
            is MacroRunState.Stopped -> {
                badge.visibility = View.VISIBLE
                badge.text = "STOP"
                badge.setTextColor(0xFFF87171.toInt())
                stop.setBackgroundResource(R.drawable.bg_stop_btn_idle)
                stop.alpha = 0.78f
            }
            is MacroRunState.Error -> {
                badge.visibility = View.VISIBLE
                badge.text = "ERR"
                badge.setTextColor(0xFFFBBF24.toInt())
                stop.setBackgroundResource(R.drawable.bg_stop_btn_idle)
                stop.alpha = 0.78f
                Toast.makeText(this, macroState.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderAccessibilityDot(connected: Boolean) {
        accessibilityDot?.setBackgroundResource(
            if (connected) R.drawable.bg_status_dot_ok else R.drawable.bg_status_dot_off
        )
    }

    private fun setMinimized(minimized: Boolean) {
        isMinimized = minimized
        pillContainer?.visibility = if (minimized) View.GONE else View.VISIBLE
        minimizedBubble?.visibility = if (minimized) View.VISIBLE else View.GONE
        val view = rootView
        val params = layoutParams
        if (view != null && params != null) {
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    private fun openCalibrationMode() {
        if (calibrationController?.isShowing == true) return
        cancelAutoReload()
        voiceAskCoordinator?.cancel()
        MacroExecutionBridge.stopMacro()
        ExploreForegroundService.stop(this)
        trackingOverlaySync = false
        syncStatusController?.dismiss()
        rootView?.visibility = View.GONE

        val controller = CalibrationOverlayController(
            context = this,
            windowManager = windowManager,
            repository = repository
        ) {
            calibrationController = null
            rootView?.visibility = View.VISIBLE
            renderMacroButtons(repository.currentConfig, MacroExecutionBridge.runState.value)
        }
        calibrationController = controller
        controller.show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        target: View,
        overlayRoot: View,
        params: WindowManager.LayoutParams,
        onClick: (() -> Unit)?
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false

        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val bounds = windowManager.currentWindowMetrics.bounds
                        val maxX = (bounds.width() - overlayRoot.width).coerceAtLeast(0)
                        val maxY = (bounds.height() - overlayRoot.height).coerceAtLeast(0)
                        params.x = (initialX + dx).coerceIn(0, maxX)
                        params.y = (initialY + dy).coerceIn(0, maxY)
                        runCatching { windowManager.updateViewLayout(overlayRoot, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        onClick?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun removeOverlayView() {
        rootView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        rootView = null
        layoutParams = null
    }

    private fun stopEverythingAndSelf() {
        isDestroying = true
        cancelAutoReload()
        teardownVoiceAsk()
        MacroExecutionBridge.stopMacro()
        ExploreForegroundService.stop(this)
        calibrationController?.dismiss()
        calibrationController = null
        syncStatusController?.dismiss()
        syncStatusController = null
        removeOverlayView()
        _isRunning.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
        private const val EXTRA_PERMANENTLY_DENIED = "extra_permanently_denied"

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
    }
}

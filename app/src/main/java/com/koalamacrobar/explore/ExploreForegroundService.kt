package com.koalamacrobar.explore

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.koalamacrobar.MainActivity
import com.koalamacrobar.R
import com.koalamacrobar.data.MacroRepository
import com.koalamacrobar.service.MacroExecutionBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Foreground service that owns an Explore Mode session, holds a CPU WakeLock plus an
 * always-on-top FLAG_KEEP_SCREEN_ON status banner, and ensures Android does not kill
 * long overnight runs while strictly respecting the 200-step and 4-hour hard caps.
 */
class ExploreForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var prefs: ExplorePreferences
    private lateinit var authManager: DriveAuthManager

    private var bannerController: ExploreBannerController? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionJob: Job? = null
    private var activeSessionOrigin: ExploreSessionOrigin = ExploreSessionOrigin.EXPLICIT_EXPLORE
    private var activeSessionShowBanner: Boolean = true

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        notificationManager = getSystemService(NotificationManager::class.java)
        prefs = ExplorePreferences(this)
        authManager = DriveAuthManager(this, prefs)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START_EXPLORE) {
            ACTION_STOP_EXPLORE -> {
                val silent = intent?.getBooleanExtra(EXTRA_SILENT_STOP, false) ?: false
                stopExploreSession(userRequested = !silent)
                return START_NOT_STICKY
            }
            ACTION_START_ASK_EXPLORE -> {
                startExploreSession(
                    openMuseOnStart = true,
                    preparedSession = null,
                    origin = ExploreSessionOrigin.LEGACY_ASK
                )
                return START_NOT_STICKY
            }
            ACTION_START_PREPARED_EXPLORE -> {
                val origin = ExploreSessionOrigin.fromWireValue(
                    intent?.getStringExtra(EXTRA_SESSION_ORIGIN)
                )
                val folderId = intent?.getStringExtra(EXTRA_SESSION_FOLDER_ID)?.takeIf { it.isNotBlank() }
                val folderName = intent?.getStringExtra(EXTRA_SESSION_FOLDER_NAME)?.takeIf { it.isNotBlank() }
                if (folderId != null && folderName != null) {
                    val stepUploaded = intent.getBooleanExtra(EXTRA_INITIAL_STEP_UPLOADED, false)
                    val screenW = intent.getIntExtra(EXTRA_INITIAL_SCREEN_W, -1).takeIf { it > 0 }
                    val screenH = intent.getIntExtra(EXTRA_INITIAL_SCREEN_H, -1).takeIf { it > 0 }
                    val prepared = PreparedExploreSession(
                        sessionFolder = DriveFolder(id = folderId, name = folderName),
                        initialStepAlreadyUploaded = stepUploaded,
                        initialScreenWidth = screenW,
                        initialScreenHeight = screenH,
                        initialLastAction = VoiceAskConstants.ASK_TYPE_VOICE
                    )
                    startExploreSession(
                        openMuseOnStart = false,
                        preparedSession = prepared,
                        origin = origin
                    )
                } else {
                    startExploreSession(
                        openMuseOnStart = false,
                        preparedSession = null,
                        origin = origin
                    )
                }
                return START_NOT_STICKY
            }
            ACTION_START_EXPLORE -> {
                startExploreSession(
                    openMuseOnStart = false,
                    preparedSession = null,
                    origin = ExploreSessionOrigin.EXPLICIT_EXPLORE
                )
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        ExploreSessionManager.setAskLaunching(false)
        sessionJob?.cancel()
        sessionJob = null
        bannerController?.dismiss()
        bannerController = null
        ExploreSessionManager.setBannerVisible(false)
        ExploreSessionManager.setSessionOrigin(null)
        releaseWakeLock()
        if (ExploreSessionManager.isRunning.value) {
            ExploreSessionManager.updateState(
                ExploreState.Ended(
                    sessionId = null,
                    totalSteps = 0,
                    reason = "Explore service stopped",
                    isError = false
                )
            )
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startExploreSession(
        openMuseOnStart: Boolean,
        preparedSession: PreparedExploreSession? = null,
        origin: ExploreSessionOrigin = ExploreSessionOrigin.EXPLICIT_EXPLORE
    ) {
        val initialDetail = when {
            origin == ExploreSessionOrigin.INSTRUCTIONS_PAD -> "Pad instructions sent — waiting for Mark..."
            preparedSession != null -> "Voice ASK sent — waiting for Mark..."
            openMuseOnStart -> "Starting Explore & opening Muse..."
            else -> "Starting Explore session..."
        }
        startAsForeground(step = 0, detail = initialDetail)

        val previousJob = sessionJob
        if (previousJob?.isActive == true) {
            if (preparedSession == null) {
                Toast.makeText(
                    this,
                    "Explore Mode is already running — tap STOP to end.",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            // Voice ASK / pad created a fresh session folder; replace the existing polling session cleanly.
            sessionJob = null
            previousJob.cancel()
        }

        val validationError = validatePrerequisites(requireBridgeFolder = preparedSession == null)
        if (validationError != null) {
            Toast.makeText(this, validationError, Toast.LENGTH_LONG).show()
            ExploreSessionManager.updateState(
                ExploreState.Ended(
                    sessionId = null,
                    totalSteps = 0,
                    reason = validationError,
                    isError = true
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        val bridgeFolderId = prefs.bridgeFolderId.orEmpty()

        // Cancel any running macro so gestures cannot collide.
        MacroExecutionBridge.stopMacro()

        acquireWakeLock()

        val showBanner = ExploreBannerPolicy.shouldShowBanner(
            origin = origin,
            showBannerForPadSessions = prefs.showExploreBannerForPadSessions
        )
        activeSessionOrigin = origin
        activeSessionShowBanner = showBanner
        ExploreSessionManager.setSessionOrigin(origin)

        if (showBanner) {
            val banner = bannerController ?: ExploreBannerController(
                context = this,
                windowManager = windowManager,
                onStopRequested = { stopExploreSession(userRequested = true) }
            ).also { bannerController = it }
            banner.show(
                step = if (preparedSession?.initialStepAlreadyUploaded == true) 1 else 0,
                subtitle = when {
                    origin == ExploreSessionOrigin.INSTRUCTIONS_PAD ->
                        "Pad instructions sent — waiting for Mark..."
                    preparedSession != null -> "Voice ASK sent — waiting for Mark..."
                    openMuseOnStart -> "Opening Muse..."
                    else -> "Preparing Drive folders..."
                }
            )
            ExploreSessionManager.setBannerVisible(banner.isShowing)
        } else {
            bannerController?.dismiss()
            bannerController = null
            ExploreSessionManager.setBannerVisible(false)
        }

        if (openMuseOnStart) {
            ExploreSessionManager.setAskLaunching(true)
            ExploreSessionManager.updateState(
                ExploreState.Running(
                    sessionId = "ask",
                    step = 0,
                    phase = "Opening Muse..."
                )
            )
        }

        val driveClient = GoogleDriveBridgeClient(tokenProvider = authManager)
        val logStore = ExploreLogStore(filesDir)
        val tempDir = File(cacheDir, "explore_screenshots")
        val runner = ExploreSessionRunner(
            device = AccessibilityExploreDeviceController,
            drive = driveClient,
            logStore = logStore,
            tempDir = tempDir
        )

        val beforeFirstStep: (suspend () -> Unit)? = if (openMuseOnStart) {
            {
                try {
                    val askConfig = MacroRepository.getInstance(this@ExploreForegroundService)
                        .currentConfig
                        .askMuse
                    val gateway = AndroidAskMuseGateway(
                        context = this@ExploreForegroundService,
                        windowManager = windowManager
                    )
                    val museRunner = AskMuseSequenceRunner(gateway = gateway)
                    val outcome = museRunner.run(askConfig) { phase ->
                        serviceScope.launch(Dispatchers.Main.immediate) {
                            bannerController?.update(step = 0, subtitle = phase)
                            updateNotification(step = 0, detail = phase)
                        }
                    }
                    if (outcome is AskMuseOutcome.Failure) {
                        withContext(Dispatchers.Main.immediate) {
                            Toast.makeText(
                                this@ExploreForegroundService,
                                "Explore started, but Muse failed: ${outcome.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    withContext(Dispatchers.Main.immediate) {
                        Toast.makeText(
                            this@ExploreForegroundService,
                            "Explore started, but Muse failed: ${e.message ?: e.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } finally {
                    ExploreSessionManager.setAskLaunching(false)
                }
            }
        } else {
            null
        }

        val newJob = serviceScope.launch(Dispatchers.Default) {
            val currentJob = coroutineContext[Job]
            if (previousJob != null && previousJob.isActive) {
                runCatching { previousJob.join() }
            }
            val runConfig = ExploreRunConfig(
                bridgeFolderId = bridgeFolderId,
                maxSteps = ExploreConstants.MAX_STEPS,
                maxTotalActions = ExploreConstants.MAX_TOTAL_ACTIONS,
                maxDurationMs = ExploreConstants.MAX_DURATION_MS,
                pollIntervalMs = ExploreConstants.POLL_INTERVAL_MS,
                pollTimeoutMs = ExploreConstants.POLL_TIMEOUT_MS,
                preparedSession = preparedSession
            )

            val result = runner.run(
                config = runConfig,
                beforeFirstStep = beforeFirstStep
            ) { state ->
                if (sessionJob !== currentJob) return@run
                ExploreSessionManager.updateState(state)
                serviceScope.launch(Dispatchers.Main.immediate) {
                    if (sessionJob === currentJob) {
                        renderState(state)
                    }
                }
            }

            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (sessionJob !== currentJob) {
                    return@withContext
                }
                val uploadNote = if (result.logUploaded) "log uploaded" else "log saved locally"
                val summary = buildString {
                    if (result.sessionId != null) {
                        append(result.sessionId)
                        append(" • ")
                    }
                    append("${result.totalSteps} steps • ${result.endReason} ($uploadNote)")
                }
                prefs.lastSessionSummary = summary

                if (ExploreBannerPolicy.shouldShowLifecycleToasts(
                        origin = activeSessionOrigin,
                        showBannerForPadSessions = activeSessionShowBanner
                    )
                ) {
                    Toast.makeText(
                        this@ExploreForegroundService,
                        "Explore ended: ${result.endReason}",
                        Toast.LENGTH_LONG
                    ).show()
                }

                cleanupAndStopSelf()
            }
        }
        sessionJob = newJob
    }

    private fun stopExploreSession(userRequested: Boolean) {
        // Hide the banner immediately so STOP gives instant tactile/visual feedback.
        bannerController?.dismiss()
        bannerController = null
        ExploreSessionManager.setBannerVisible(false)

        ExploreSessionManager.setAskLaunching(false)

        val job = sessionJob
        if (job != null && job.isActive) {
            if (userRequested &&
                ExploreBannerPolicy.shouldShowLifecycleToasts(
                    origin = activeSessionOrigin,
                    showBannerForPadSessions = activeSessionShowBanner
                )
            ) {
                Toast.makeText(this, "Stopping Explore Mode...", Toast.LENGTH_SHORT).show()
            }
            job.cancel()
        } else {
            cleanupAndStopSelf()
        }
    }

    private fun renderState(state: ExploreState) {
        when (state) {
            is ExploreState.Running -> {
                val subtitle = state.detail ?: state.phase
                if (activeSessionShowBanner) {
                    bannerController?.update(step = state.step, subtitle = subtitle)
                }
                updateNotification(step = state.step, detail = subtitle)
            }
            is ExploreState.Ended -> {
                bannerController?.dismiss()
                bannerController = null
                ExploreSessionManager.setBannerVisible(false)
            }
            is ExploreState.Idle -> {
                bannerController?.dismiss()
                bannerController = null
                ExploreSessionManager.setBannerVisible(false)
            }
        }
    }

    private fun validatePrerequisites(requireBridgeFolder: Boolean = true): String? {
        if (!Settings.canDrawOverlays(this)) {
            return "Grant 'Display over other apps' permission first."
        }
        if (!MacroExecutionBridge.isConnected()) {
            return "Enable Koala Macro Bar Runner in Accessibility Settings first."
        }
        if (!authManager.isSignedInWithRequiredScopes()) {
            return "Sign in to Google Drive in the Koala Macro Bar dashboard first."
        }
        if (requireBridgeFolder && prefs.bridgeFolderId.isNullOrBlank()) {
            return "Pick or create the 'Agent Bridge' Drive folder in the dashboard first."
        }
        return null
    }

    private fun startAsForeground(step: Int, detail: String) {
        val notification = buildNotification(step, detail)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    private fun updateNotification(step: Int, detail: String) {
        notificationManager.notify(NOTIFICATION_ID, buildNotification(step, detail))
    }

    private fun buildNotification(step: Int, detail: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, ExploreForegroundService::class.java).setAction(ACTION_STOP_EXPLORE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_koala_pill)
            .setContentTitle(getString(R.string.explore_banner_format, step))
            .setContentText(detail)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.action_stop_explore), stopIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.explore_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.explore_notification_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        val powerManager = getSystemService(PowerManager::class.java)
        val lock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            WAKE_LOCK_TAG
        ).apply {
            setReferenceCounted(false)
            // Hard safety timeout: 4h session cap + 5m buffer for final log upload.
            acquire(ExploreConstants.MAX_DURATION_MS + 5L * 60L * 1000L)
        }
        wakeLock = lock
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            runCatching {
                if (lock.isHeld) {
                    lock.release()
                }
            }
        }
        wakeLock = null
    }

    private fun cleanupAndStopSelf() {
        sessionJob = null
        bannerController?.dismiss()
        bannerController = null
        ExploreSessionManager.setBannerVisible(false)
        ExploreSessionManager.setSessionOrigin(null)
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        const val ACTION_START_EXPLORE = "com.koalamacrobar.action.START_EXPLORE"
        const val ACTION_START_ASK_EXPLORE = "com.koalamacrobar.action.START_ASK_EXPLORE"
        const val ACTION_START_PREPARED_EXPLORE = "com.koalamacrobar.action.START_PREPARED_EXPLORE"
        const val ACTION_STOP_EXPLORE = "com.koalamacrobar.action.STOP_EXPLORE"

        private const val EXTRA_SESSION_FOLDER_ID = "extra_session_folder_id"
        private const val EXTRA_SESSION_FOLDER_NAME = "extra_session_folder_name"
        private const val EXTRA_INITIAL_STEP_UPLOADED = "extra_initial_step_uploaded"
        private const val EXTRA_INITIAL_SCREEN_W = "extra_initial_screen_w"
        private const val EXTRA_INITIAL_SCREEN_H = "extra_initial_screen_h"
        private const val EXTRA_SESSION_ORIGIN = "extra_session_origin"
        private const val EXTRA_SILENT_STOP = "extra_silent_stop"

        private const val CHANNEL_ID = "koala_macro_bar_explore"
        private const val NOTIFICATION_ID = 1043
        private const val WAKE_LOCK_TAG = "KoalaMacroBar:ExploreWakeLock"

        fun start(context: Context) {
            val intent = Intent(context, ExploreForegroundService::class.java)
                .setAction(ACTION_START_EXPLORE)
            context.startForegroundService(intent)
        }

        fun startAsk(context: Context) {
            val intent = Intent(context, ExploreForegroundService::class.java)
                .setAction(ACTION_START_ASK_EXPLORE)
            context.startForegroundService(intent)
        }

        fun startPreparedSession(
            context: Context,
            sessionFolder: DriveFolder,
            initialStepAlreadyUploaded: Boolean,
            screenWidth: Int?,
            screenHeight: Int?,
            origin: ExploreSessionOrigin = ExploreSessionOrigin.VOICE_ASK
        ) {
            val intent = Intent(context, ExploreForegroundService::class.java)
                .setAction(ACTION_START_PREPARED_EXPLORE)
                .putExtra(EXTRA_SESSION_FOLDER_ID, sessionFolder.id)
                .putExtra(EXTRA_SESSION_FOLDER_NAME, sessionFolder.name)
                .putExtra(EXTRA_INITIAL_STEP_UPLOADED, initialStepAlreadyUploaded)
                .putExtra(EXTRA_SESSION_ORIGIN, origin.wireValue)
            if (screenWidth != null && screenHeight != null) {
                intent.putExtra(EXTRA_INITIAL_SCREEN_W, screenWidth)
                intent.putExtra(EXTRA_INITIAL_SCREEN_H, screenHeight)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context, silent: Boolean = false) {
            if (ExploreSessionManager.isRunning.value) {
                val intent = Intent(context, ExploreForegroundService::class.java)
                    .setAction(ACTION_STOP_EXPLORE)
                    .putExtra(EXTRA_SILENT_STOP, silent)
                context.startService(intent)
            }
        }
    }
}

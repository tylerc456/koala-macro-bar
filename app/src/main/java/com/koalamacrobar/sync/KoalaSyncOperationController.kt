package com.koalamacrobar.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

/**
 * Coordinates single-flight Koala Sync UI operations (grant resolution, write probe, song sync).
 *
 * Tracks [isBusy] / [busyLabel] via an explicit field instead of `Job.isActive` so that:
 * 1. The UI sees `isBusy == true` synchronously before any coroutine suspension.
 * 2. Inside `finally`, [busyLabel] is cleared *before* [onStateChanged] runs, guaranteeing
 *    buttons re-enable immediately without waiting for `Job` completion or Activity resume.
 * 3. Every thrown error (including [TimeoutCancellationException]) is surfaced via [onError]
 *    rather than silently dropped.
 */
class KoalaSyncOperationController {

    var busyLabel: String? = null
        private set

    val isBusy: Boolean
        get() = busyLabel != null

    private var activeJob: Job? = null

    fun launch(
        scope: CoroutineScope,
        label: String,
        onStateChanged: () -> Unit,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit = {},
        block: suspend () -> Unit
    ): Boolean {
        if (isBusy) return false
        busyLabel = label
        onStateChanged()

        val job = scope.launch {
            try {
                block()
            } catch (e: TimeoutCancellationException) {
                onError(e)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                onError(t)
            } finally {
                busyLabel = null
                activeJob = null
                onFinally()
                onStateChanged()
            }
        }
        // On Dispatchers.Main.immediate, the block may already have finished synchronously;
        // only store activeJob while busy so we never hold a stale reference.
        if (isBusy) {
            activeJob = job
        }
        return true
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        busyLabel = null
    }
}

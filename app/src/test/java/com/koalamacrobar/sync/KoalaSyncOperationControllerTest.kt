package com.koalamacrobar.sync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KoalaSyncOperationControllerTest {

    @Test
    fun busyStateClearsBeforeFinallyStateCallbackRuns() = runTest {
        val controller = KoalaSyncOperationController()
        val observed = mutableListOf<Pair<Boolean, String?>>()
        var finallyRan = false

        val started = controller.launch(
            scope = this,
            label = "Inspecting granted folder…",
            onStateChanged = { observed += controller.isBusy to controller.busyLabel },
            onError = { error("Unexpected error: $it") },
            onFinally = { finallyRan = true }
        ) {
            delay(50)
        }

        assertTrue(started)
        // Immediately busy before coroutine finishes.
        assertEquals(listOf(true to "Inspecting granted folder…"), observed)

        advanceUntilIdle()

        assertTrue(finallyRan)
        assertFalse(controller.isBusy)
        assertNull(controller.busyLabel)
        // Crucial regression check for Bug 1: the callback inside finally MUST observe isBusy == false.
        assertEquals(
            listOf(
                true to "Inspecting granted folder…",
                false to null
            ),
            observed
        )
    }

    @Test
    fun clearsBusyStateAndSurfacesExceptionOnFailure() = runTest {
        val controller = KoalaSyncOperationController()
        val observedBusy = mutableListOf<Boolean>()
        val errors = mutableListOf<Throwable>()
        var finallyRan = false

        controller.launch(
            scope = this,
            label = "Syncing songs from Drive…",
            onStateChanged = { observedBusy += controller.isBusy },
            onError = { errors += it },
            onFinally = { finallyRan = true }
        ) {
            delay(10)
            throw IllegalStateException("Drive token failed")
        }

        advanceUntilIdle()

        assertTrue(finallyRan)
        assertFalse(controller.isBusy)
        assertEquals(listOf(true, false), observedBusy)
        assertEquals(1, errors.size)
        assertEquals("Drive token failed", errors.single().message)
    }

    @Test
    fun surfacesTimeoutCancellationExceptionAndClearsBusyState() = runTest {
        val controller = KoalaSyncOperationController()
        val errors = mutableListOf<Throwable>()

        controller.launch(
            scope = this,
            label = "Syncing songs from Drive…",
            onStateChanged = {},
            onError = { errors += it }
        ) {
            withTimeout(100) {
                delay(10_000)
            }
        }

        advanceUntilIdle()

        assertFalse(controller.isBusy)
        assertEquals(1, errors.size)
        assertTrue(errors.single() is kotlinx.coroutines.TimeoutCancellationException)
    }

    @Test
    fun rejectsConcurrentLaunchWhileBusyAndAllowsNextLaunchAfterCompletion() = runTest {
        val controller = KoalaSyncOperationController()
        var runs = 0

        assertTrue(
            controller.launch(this, "First", onStateChanged = {}, onError = {}) {
                delay(50)
                runs++
            }
        )
        assertFalse(
            controller.launch(this, "Second", onStateChanged = {}, onError = {}) {
                runs++
            }
        )

        advanceUntilIdle()
        assertEquals(1, runs)
        assertFalse(controller.isBusy)

        assertTrue(
            controller.launch(this, "Third", onStateChanged = {}, onError = {}) {
                runs++
            }
        )
        advanceUntilIdle()
        assertEquals(2, runs)
        assertFalse(controller.isBusy)
    }
}

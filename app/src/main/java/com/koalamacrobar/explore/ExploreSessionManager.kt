package com.koalamacrobar.explore

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared reactive state bridge for Explore Mode observed by ExploreForegroundService,
 * FloatingOverlayService, and MainActivity.
 */
object ExploreSessionManager {

    private val _state = MutableStateFlow<ExploreState>(ExploreState.Idle)
    val state: StateFlow<ExploreState> = _state.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    internal fun updateState(newState: ExploreState) {
        _state.value = newState
        _isRunning.value = newState is ExploreState.Running
    }

    internal fun resetToIdle() {
        _state.value = ExploreState.Idle
        _isRunning.value = false
    }
}

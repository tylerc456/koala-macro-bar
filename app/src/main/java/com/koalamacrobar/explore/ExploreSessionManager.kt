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

    private val _isAskLaunching = MutableStateFlow(false)
    val isAskLaunching: StateFlow<Boolean> = _isAskLaunching.asStateFlow()

    private val _isBannerVisible = MutableStateFlow(false)
    val isBannerVisible: StateFlow<Boolean> = _isBannerVisible.asStateFlow()

    private val _sessionOrigin = MutableStateFlow<ExploreSessionOrigin?>(null)
    val sessionOrigin: StateFlow<ExploreSessionOrigin?> = _sessionOrigin.asStateFlow()

    internal fun updateState(newState: ExploreState) {
        _state.value = newState
        _isRunning.value = newState is ExploreState.Running
        if (newState !is ExploreState.Running) {
            _isAskLaunching.value = false
            _isBannerVisible.value = false
            _sessionOrigin.value = null
        }
    }

    internal fun setAskLaunching(launching: Boolean) {
        _isAskLaunching.value = launching
    }

    internal fun setBannerVisible(visible: Boolean) {
        _isBannerVisible.value = visible
    }

    internal fun setSessionOrigin(origin: ExploreSessionOrigin?) {
        _sessionOrigin.value = origin
    }

    internal fun resetToIdle() {
        _state.value = ExploreState.Idle
        _isRunning.value = false
        _isAskLaunching.value = false
        _isBannerVisible.value = false
        _sessionOrigin.value = null
    }
}

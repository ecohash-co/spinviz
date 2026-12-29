package com.sendspin.tv.doorbell

import androidx.annotation.VisibleForTesting
import com.sendspin.logging.SpinLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Doorbell overlay state machine (Issue 7).
 *
 * ```
 * Idle --event--> Announcing (fade-in + duck)
 * Announcing --announce done--> Showing (timer N)
 * Showing --BACK or timeout--> Dismissing (fade-out + unduck)
 * Dismissing --done--> Idle
 * ```
 *
 * A new event while Showing **resets the timer** (coalesce, no stack).
 *
 * Pure enough for unit tests: inject [scope], [duck], [unduck], durations.
 */
class DoorbellOverlayCoordinator(
    private val scope: CoroutineScope,
    private val duck: (factor: Float) -> Unit,
    private val unduck: () -> Unit,
    private val duckFactor: () -> Float,
    private val showDurationMs: () -> Long,
    private val announceMs: Long = ANNOUNCE_MS,
    private val dismissMs: Long = DISMISS_MS,
) {
    enum class Phase { Idle, Announcing, Showing, Dismissing }

    data class UiState(
        val phase: Phase = Phase.Idle,
        val title: String = "",
        val subtitle: String = "",
        val cameraEntity: String = "",
        /** True while Announcing / Showing / Dismissing (overlay mounted). */
        val visible: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var phaseJob: Job? = null
    private val lastEvent = AtomicReference<DoorbellEvent?>(null)
    private var activeCamera: String = ""
    private var activeTitle: String = ""
    private val lock = Any()
    private var ducked = false

    val phase: Phase get() = _state.value.phase
    val isVisible: Boolean get() = _state.value.visible

    /**
     * Handle a ding. [title] / [cameraEntity] come from prefs (and optional
     * event hints).
     */
    fun onDoorbellEvent(
        event: DoorbellEvent,
        title: String,
        cameraEntity: String,
    ) {
        synchronized(lock) {
            lastEvent.set(event)
            val resolvedTitle = event.titleHint?.takeIf { it.isNotBlank() } ?: title
            val resolvedCamera = event.cameraEntityHint?.takeIf { it.isNotBlank() }
                ?: cameraEntity
            val subtitle = event.entityId

            when (_state.value.phase) {
                Phase.Idle, Phase.Dismissing -> {
                    // Fresh show (or interrupt dismiss).
                    beginShow(resolvedTitle, subtitle, resolvedCamera)
                }
                Phase.Announcing, Phase.Showing -> {
                    // Coalesce: update copy + reset show timer.
                    activeTitle = resolvedTitle
                    activeCamera = resolvedCamera
                    emit(
                        phase = if (_state.value.phase == Phase.Announcing) {
                            Phase.Announcing
                        } else {
                            Phase.Showing
                        },
                        title = resolvedTitle,
                        subtitle = subtitle,
                        camera = resolvedCamera,
                        visible = true,
                    )
                    if (_state.value.phase == Phase.Showing || _state.value.phase == Phase.Announcing) {
                        // Restart from Showing timer after announce window if still announcing.
                        scheduleFromCurrentPhase()
                    }
                    SpinLog.i(TAG, "coalesced ding entity=${event.entityId}")
                }
            }
        }
    }

    /** BACK / early dismiss. Restores volume. */
    fun dismiss() {
        synchronized(lock) {
            when (_state.value.phase) {
                Phase.Idle -> return
                Phase.Dismissing -> return
                Phase.Announcing, Phase.Showing -> startDismiss()
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            phaseJob?.cancel()
            phaseJob = null
            applyUnduck()
            emit(Phase.Idle, "", "", "", visible = false)
            lastEvent.set(null)
        }
    }

    private fun beginShow(title: String, subtitle: String, camera: String) {
        phaseJob?.cancel()
        activeTitle = title
        activeCamera = camera
        val factor = applyDuck()
        emit(Phase.Announcing, title, subtitle, camera, visible = true)
        SpinLog.i(TAG, "announcing title='$title' camera='$camera' duck=$factor")
        phaseJob = scope.launch {
            delay(announceMs)
            if (_state.value.phase != Phase.Announcing) return@launch
            emit(Phase.Showing, activeTitle, subtitle, activeCamera, visible = true)
            val showMs = showDurationMs().coerceAtLeast(1_000L)
            SpinLog.i(TAG, "showing for ${showMs}ms")
            delay(showMs)
            if (_state.value.phase == Phase.Showing) {
                startDismiss()
            }
        }
    }

    private fun scheduleFromCurrentPhase() {
        val current = _state.value
        phaseJob?.cancel()
        phaseJob = scope.launch {
            if (current.phase == Phase.Announcing) {
                delay(announceMs)
                if (_state.value.phase != Phase.Announcing) return@launch
                emit(Phase.Showing, activeTitle, current.subtitle, activeCamera, visible = true)
            }
            val showMs = showDurationMs().coerceAtLeast(1_000L)
            delay(showMs)
            if (_state.value.phase == Phase.Showing || _state.value.phase == Phase.Announcing) {
                // If still announcing after coalesced announce wait, treat as show done.
                startDismiss()
            }
        }
    }

    private fun startDismiss() {
        synchronized(lock) {
            when (_state.value.phase) {
                Phase.Idle, Phase.Dismissing -> return
                Phase.Announcing, Phase.Showing -> Unit
            }
            phaseJob?.cancel()
            val s = _state.value
            emit(Phase.Dismissing, s.title, s.subtitle, s.cameraEntity, visible = true)
            applyUnduck()
            SpinLog.i(TAG, "dismissing")
            phaseJob = scope.launch {
                delay(dismissMs)
                synchronized(lock) {
                    if (_state.value.phase == Phase.Dismissing) {
                        emit(Phase.Idle, "", "", "", visible = false)
                        SpinLog.i(TAG, "idle")
                    }
                }
            }
        }
    }

    /** @return factor actually applied (or the current factor if already ducked). */
    private fun applyDuck(): Float {
        val factor = duckFactor().coerceIn(0.05f, 1f)
        if (!ducked) {
            runCatching { duck(factor) }
            ducked = true
        }
        return factor
    }

    private fun applyUnduck() {
        if (!ducked) return
        runCatching { unduck() }
        ducked = false
    }

    private fun emit(
        phase: Phase,
        title: String,
        subtitle: String,
        camera: String,
        visible: Boolean,
    ) {
        _state.value = UiState(
            phase = phase,
            title = title,
            subtitle = subtitle,
            cameraEntity = camera,
            visible = visible,
        )
    }

    @VisibleForTesting
    internal fun debugForcePhase(phase: Phase) {
        _state.value = _state.value.copy(phase = phase, visible = phase != Phase.Idle)
    }

    companion object {
        private const val TAG = "DoorbellCoordinator"
        const val ANNOUNCE_MS = 250L
        const val DISMISS_MS = 300L
    }
}

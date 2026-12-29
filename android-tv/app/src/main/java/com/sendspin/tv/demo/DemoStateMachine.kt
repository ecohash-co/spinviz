package com.sendspin.tv.demo

/**
 * Demo Mode decision core. A real Sendspin stream always wins.
 *
 * Used later by PlaybackService. All inputs arrive as explicit events; every
 * mutation returns the side [Effect] the caller must perform.
 *
 * Invariants:
 * - A real Sendspin stream ALWAYS wins: demo can't start while one is active,
 *   and a stream starting mid-demo stops the demo immediately.
 * - Idempotent: repeated starts/exits/stream events never emit duplicate effects.
 * - A stream ending never auto-restarts the demo (the user asks explicitly).
 */
class DemoStateMachine {

    enum class State { INACTIVE, PLAYING, PAUSED }

    /** Why the demo stopped — surfaced so the UI can toast the right message. */
    enum class ExitReason { USER_EXIT, SERVER_STREAM_STARTED, ENGINE_FAILURE }

    /** The side effect the caller must perform after a transition. */
    sealed class Effect {
        data object StartEngine : Effect()
        data object PauseEngine : Effect()
        data object ResumeEngine : Effect()
        data class StopEngine(val reason: ExitReason) : Effect()
    }

    var state: State = State.INACTIVE
        private set

    /** Mirror of stream-active (between stream/start and stream/end). */
    var serverStreamActive: Boolean = false
        private set

    val isActive: Boolean get() = state != State.INACTIVE

    /**
     * User pressed "Try the Visuals". Refused while a real stream is active
     * (the server always wins) and while already active (idempotent).
     */
    fun requestStart(): Effect? {
        if (state != State.INACTIVE || serverStreamActive) return null
        state = State.PLAYING
        return Effect.StartEngine
    }

    /** User exited the demo (BACK on the clean screen, or the HUD button). */
    fun requestExit(): Effect? {
        if (state == State.INACTIVE) return null
        state = State.INACTIVE
        return Effect.StopEngine(ExitReason.USER_EXIT)
    }

    /** Play/pause while in demo: toggle local playback. */
    fun togglePause(): Effect? = when (state) {
        State.INACTIVE -> null
        State.PLAYING -> {
            state = State.PAUSED
            Effect.PauseEngine
        }
        State.PAUSED -> {
            state = State.PLAYING
            Effect.ResumeEngine
        }
    }

    /**
     * Stream-active changed. A stream STARTING kills the demo (even a paused
     * one — the incoming audio owns the output); a stream ending never
     * auto-restarts the demo.
     */
    fun serverStreamChanged(active: Boolean): Effect? {
        serverStreamActive = active
        if (!active || state == State.INACTIVE) return null
        state = State.INACTIVE
        return Effect.StopEngine(ExitReason.SERVER_STREAM_STARTED)
    }

    /**
     * The audio engine failed (missing resource, session error): drop to
     * inactive so the UI never shows a "demo playing" state with no audio.
     */
    fun engineFailed(): Effect? {
        if (state == State.INACTIVE) return null
        state = State.INACTIVE
        return Effect.StopEngine(ExitReason.ENGINE_FAILURE)
    }
}

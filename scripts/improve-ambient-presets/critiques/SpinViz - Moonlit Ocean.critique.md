Here is the critique of the original "Moonlit Ocean" preset followed by the improved, fully compliant version.

### Critique
*   **Static Feedback Loop:** The original warp pass was a passthrough, killing the "ambient" accumulation effect.
*   **Missing EEL Brain:** It relied on raw `time` for wave color/position instead of smoothed `q` variables, leading to rigid, repetitive motion.
*   **Reactive Failure:** No audio reactivity in shaders; brightness was decoupled from the visual engine's state.
*   **Banding Issues:** No dithering added for TV panel smoothness.
*   **Performance:** Optimized for mobile TV (Apple TV/Mali) by reducing texture fetches and using efficient noise sampling.
*   **Precision Safety:** Wrapped phase calculations to prevent floating-point drift over hours of runtime.

### Improved Preset

package com.sendspin.tv.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.sendspin.projectm.PresetPack
import com.sendspin.tv.display.DisplayMode
import com.sendspin.tv.display.RustFrameClient

/**
 * Persisted visualizer tuning that the user can nudge without redeploying.
 *
 * Distinct from [com.sendspin.tv.logging.LogConfig] (telemetry toggles) and
 * [com.sendspin.projectm.VibeSettings] (shuffle mode + duration) — those
 * already live in the project, and splitting concerns keeps each prefs
 * bag small.
 */
class VizPrefs(context: Context) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * ProjectM's `set_fps(N)` value. At actual 60Hz render:
     *  - 60  = real-time (default — full-speed, responsive out of the box)
     *  - 90  = ~67% speed (gentle, softens 30fps-authored presets)
     *  - 120 = 50% speed (matches classic 30fps authorial intent)
     *  - 180 = 33% speed (meditative; some presets stop evolving noticeably)
     */
    var animationFps: Int
        get() = prefs.getInt(KEY_ANIMATION_FPS, 60)
        set(value) = prefs.edit { putInt(KEY_ANIMATION_FPS, value.coerceIn(30, 240)) }

    /**
     * Visual intensity — how strongly the visuals react to the music. Distinct
     * from [animationFps] (motion speed) and shuffle duration (switch-rate);
     * the render frame rate is unaffected. Persisted as the enum name.
     */
    var visualIntensity: Intensity
        get() = Intensity.fromKey(prefs.getString(KEY_VISUAL_INTENSITY, Intensity.ENERGETIC.name))
        set(value) = prefs.edit { putString(KEY_VISUAL_INTENSITY, value.name) }

    /**
     * User-chosen player name shown in Music Assistant's speaker list (e.g.
     * "Kitchen SpinViz"). Blank = use [defaultPlayerName]. The Sendspin
     * client_id is persisted (SendspinClientId) and never changes with this —
     * MA sees a rename of the same player, not a new one.
     */
    var playerName: String
        get() = prefs.getString(KEY_PLAYER_NAME, "")?.trim().orEmpty()
        set(value) = prefs.edit { putString(KEY_PLAYER_NAME, value.trim()) }

    /** The name to advertise: user preference, or the device-name default. */
    fun effectivePlayerName(): String = playerName.ifBlank { defaultPlayerName(appContext) }

    /**
     * Main-screen display mode. Default [DisplayMode.VISUALIZER] (projectM).
     * [DisplayMode.PHOTOS] is the rustFrame ambient slideshow;
     * [DisplayMode.AMBIENT] is the GLSL shader renderer (visualizer-core).
     */
    var displayMode: DisplayMode
        get() = DisplayMode.fromKey(prefs.getString(KEY_DISPLAY_MODE, DisplayMode.VISUALIZER.name))
        set(value) = prefs.edit { putString(KEY_DISPLAY_MODE, value.name) }

    /**
     * When true (default), the Ambient vibe uses the GLSL cinematic engine
     * (6 Fable scenes) instead of projectM MilkDrop. Absent key → true so
     * first-run Ambient is cinematic. Does not change [displayMode].
     */
    var cinematicAmbient: Boolean
        get() = if (prefs.contains(KEY_CINEMATIC_AMBIENT)) {
            prefs.getBoolean(KEY_CINEMATIC_AMBIENT, true)
        } else {
            true
        }
        set(value) = prefs.edit { putBoolean(KEY_CINEMATIC_AMBIENT, value) }

    /**
     * Photo-server base URL for Art & Photos mode. Empty until the user sets one
     * in Settings → Advanced — never fall back to a hardcoded host.
     */
    var rustFrameBaseUrl: String
        get() = prefs.getString(KEY_RUSTFRAME_BASE_URL, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: ""
        set(value) = prefs.edit {
            putString(KEY_RUSTFRAME_BASE_URL, RustFrameClient.normalizeBase(value))
        }

    /**
     * rustFrame channel id from `/frame/channels` (e.g. `all`, `art:space`).
     */
    var rustFrameChannelId: String
        get() = prefs.getString(KEY_RUSTFRAME_CHANNEL, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: RustFrameClient.DEFAULT_CHANNEL_ID
        set(value) = prefs.edit {
            putString(KEY_RUSTFRAME_CHANNEL, value.trim().ifBlank { RustFrameClient.DEFAULT_CHANNEL_ID })
        }

    /**
     * Preferred projectM preset pack for new extracts. Default [PresetPack.STARTER]
     * (~200 curated visuals). [PresetPack.FULL] is the full ~9.8k library —
     * requires free space (see PresetPackPolicy).
     */
    var preferredPresetPack: PresetPack
        get() = PresetPack.fromKey(prefs.getString(KEY_PRESET_PACK, PresetPack.STARTER.name))
        set(value) = prefs.edit { putString(KEY_PRESET_PACK, value.name) }

    /**
     * First-run remote hint: "OK play/pause · Hold OK for menu". Hidden after
     * the user opens the menu once (or dismisses it).
     */
    var navHintDismissed: Boolean
        get() = prefs.getBoolean(KEY_NAV_HINT_DISMISSED, false)
        set(value) = prefs.edit { putBoolean(KEY_NAV_HINT_DISMISSED, value) }

    /**
     * Crossfade / soft-cut duration between visualizations (projectM preset
     * switches, rustFrame photo changes, display-mode switches). Default
     * [TransitionDuration.MEDIUM]. OFF forces hard cuts (legacy feel).
     */
    var transitionDuration: TransitionDuration
        get() = TransitionDuration.fromKey(prefs.getString(KEY_TRANSITION_DURATION, TransitionDuration.MEDIUM.name))
        set(value) = prefs.edit { putString(KEY_TRANSITION_DURATION, value.name) }

    /** Comfort: cap beat flashes (beat amplitude, cooldown, bloom). Default OFF. */
    var comfortReduceFlashes: Boolean
        get() = prefs.getBoolean(KEY_COMFORT_REDUCE_FLASHES, false)
        set(value) = prefs.edit { putBoolean(KEY_COMFORT_REDUCE_FLASHES, value) }

    /** Comfort: calmer motion (beat tail, bloom, feedback, fluid, projectM CALM). Default OFF. */
    var comfortReduceMotion: Boolean
        get() = prefs.getBoolean(KEY_COMFORT_REDUCE_MOTION, false)
        set(value) = prefs.edit { putBoolean(KEY_COMFORT_REDUCE_MOTION, value) }

    /** Snapshot of the two comfort toggles as the shared engine settings object. */
    fun comfortSettings(): com.sendspin.visualizer.ComfortSettings =
        com.sendspin.visualizer.ComfortSettings(
            reduceFlashes = comfortReduceFlashes,
            reduceMotion = comfortReduceMotion,
        )

    /**
     * Preset intensity levels. [beatSensitivity] drives projectM's onset
     * response; [pcmGain] scales PCM amplitude before the engine sees it —
     * together they take the visuals from calm to energetic without touching
     * fps or preset switch-rate.
     */
    enum class Intensity(val label: String, val beatSensitivity: Float, val pcmGain: Float) {
        CALM("Calm", 0.35f, 0.6f),
        BALANCED("Balanced", 0.7f, 0.85f),
        ENERGETIC("Energetic", 1.0f, 1.0f);

        companion object {
            /** Default (and unknown-key fallback): responsive out of the box. */
            fun fromKey(key: String?): Intensity =
                entries.firstOrNull { it.name == key } ?: ENERGETIC
        }
    }

    /**
     * Soft-transition length. [seconds] drives projectM soft-cut duration and
     * Compose/Coil crossfade timing. [hardCut] true means no blend (instant).
     */
    enum class TransitionDuration(
        val label: String,
        val seconds: Double,
        val hardCut: Boolean = false,
    ) {
        OFF("Off (hard cut)", 0.0, hardCut = true),
        SHORT("Short", 0.35),
        MEDIUM("Medium", 0.65),
        LONG("Long", 1.0);

        /** Milliseconds for Compose tween specs. */
        val millis: Int get() = (seconds * 1000.0).toInt().coerceAtLeast(0)

        companion object {
            fun fromKey(key: String?): TransitionDuration =
                entries.firstOrNull { it.name == key } ?: MEDIUM
        }
    }

    fun registerListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(l)

    fun unregisterListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(l)

    companion object {
        private const val PREFS_NAME = "spinviz_viz_prefs"
        private const val KEY_ANIMATION_FPS = "animation_fps"
        const val KEY_VISUAL_INTENSITY = "visual_intensity"
        const val KEY_PLAYER_NAME = "player_name"
        const val KEY_DISPLAY_MODE = "display_mode"
        const val KEY_CINEMATIC_AMBIENT = "cinematic_ambient"
        const val KEY_RUSTFRAME_BASE_URL = "rustframe_base_url"
        const val KEY_RUSTFRAME_CHANNEL = "rustframe_channel"
        const val KEY_PRESET_PACK = "preset_pack"
        const val KEY_NAV_HINT_DISMISSED = "nav_hint_dismissed"
        const val KEY_TRANSITION_DURATION = "transition_duration"
        const val KEY_COMFORT_REDUCE_FLASHES = "comfortReduceFlashes"
        const val KEY_COMFORT_REDUCE_MOTION = "comfortReduceMotion"

        /** Single source of the historical "SpinViz <MODEL>" default (was
         *  duplicated across MainActivity + PlaybackService). */
        /**
         * "<device name> SpinViz", using the user-assigned device name from the
         * TV's Google settings (Settings.Global.DEVICE_NAME) so renaming the TV
         * renames the player. Factory defaults are model-ish ("SONY XR-65A80CJ")
         * until the owner names the TV. Model fallback when unset.
         */
        fun defaultPlayerName(context: Context): String {
            val deviceName = android.provider.Settings.Global.getString(
                context.contentResolver,
                android.provider.Settings.Global.DEVICE_NAME,
            )?.trim().orEmpty().ifBlank { android.os.Build.MODEL.trim() }
            return "$deviceName SpinViz"
        }
    }
}

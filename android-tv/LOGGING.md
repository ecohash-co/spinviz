# Logging & Observability

Short guide to the `:common-logging` module.

## Writing log lines

From any module (including `:sendspin-core`, `:visualizer-core`, `:projectm-renderer`):

```kotlin
import com.sendspin.logging.SpinLog

private const val TAG = "AudioDecoder"

SpinLog.i(TAG, "started decode ${format.codec} ${format.sampleRate}Hz")
SpinLog.w(TAG, "decode failed", throwable)
SpinLog.e(TAG, "fatal: $message", throwable)

// Non-fatal exception — also reported to Crashlytics if enabled
SpinLog.reportNonFatal(TAG, "queue overflow", throwable)

// Breadcrumb for crash reports (no log line emitted)
SpinLog.breadcrumb("entered rebuffer phase")

// Custom key attached to subsequent crash reports
SpinLog.setCrashKey("codec", format.codec)
```

Do NOT import `android.util.Log` in new code. The renderer/shader modules
are grandfathered in but new code uses `SpinLog`.

## Where logs go

Every `SpinLog.x(...)` call lands in **three** places:

1. **`adb logcat`** — always. Local dev.
2. **Registered sinks** (e.g. `LokiSink`) — only if initialized and enabled.
3. **Crash reporter breadcrumb** — buffered, surfaces on next crash.

Errors with a `Throwable` additionally record to the crash reporter as
non-fatal events.

## Enabling Loki

On a device:
```
adb shell am start -n co.ecohash.spinviz/com.sendspin.tv.SettingsActivity
```

Enter the Loki push URL (no default — Settings → Advanced on a debug build),
flip "Ship logs to Loki" on, tap "Send test log". Changes take effect immediately.

View in Grafana with a query like:
```
{job="spinviz", device_name="kitchen-tv"}
{job="spinviz", tag="AudioPlayer"} |= "Dropped"
```

Labels surfaced per line: `job`, `device_id`, `device_name`, `app_version`,
`manufacturer`, `model`, `tag`.

## Enabling Firebase Crashlytics

Drop `app/google-services.json` (from Firebase console → Project Settings →
"Download config") into `app/google-services.json`. Rebuild. Gradle
automatically applies the Crashlytics plugin and the app compiles
`CrashlyticsReporter`. Toggle "Report non-fatals + crashes" in Settings.

Without the JSON the build still works; Crashlytics is just a no-op.

## Throttling noisy log lines

`LokiSink` runs every log line through `RepeatThrottle` (configurable,
defaults 10-per-minute). Repeats of the same tag+first-80-chars-of-message
beyond the limit are dropped from the Loki push but still reach logcat.
This prevents a runaway loop (like the 10k-drop bug we just fixed) from
flooding Loki.

## Module layout

```
:common-logging
  SpinLog.kt        — facade
  LokiSink.kt       — Loki push + RepeatThrottle
  AndroidLogSink.kt — explicit no-op marker for tests/dev

:app
  com.sendspin.tv.logging/
    LogConfig.kt             — SharedPreferences-backed settings
    LogBootstrap.kt          — wires config → sinks + crash reporter
    (firebase source set only when google-services.json present)
    CrashlyticsReporter.kt   — Firebase adapter

:sendspin-core, :visualizer-core, :projectm-renderer
  api(project(":common-logging"))  — so transitive consumers see SpinLog
```

## Testing

`./test.sh` runs unit tests for SpinLog, LokiSink throttling, and the
app-layer logic. Uses `isReturnDefaultValues = true` so Android stubs
(`android.util.Log`) return defaults instead of throwing on the JVM.

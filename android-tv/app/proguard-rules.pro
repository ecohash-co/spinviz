# ------------------------------------------------------------------------------
# SpinViz ProGuard / R8 rules
# ------------------------------------------------------------------------------
# The app's release build runs with minify+shrink ON (see app/build.gradle.kts).
# Obfuscation stays OFF until we're consistently uploading mapping.txt to the
# Play Console — otherwise Crashlytics traces become unreadable.
#
# Guiding principle: keep only what reflection, JNI, or framework lookups
# actually need. Everything else gets shrunk away.
# ------------------------------------------------------------------------------

# Don't obfuscate yet — keeps Crashlytics output human-readable.
-dontobfuscate

# ----- JNI bridge for projectM -----
# Native code calls back into these signatures by name.
-keep class com.sendspin.projectm.ProjectMBridge { *; }
-keep class com.sendspin.projectm.ProjectMRenderer { *; }

# ----- Reflective loads -----
# LogBootstrap.rebuildCrashReporter uses Class.forName() so the Firebase-backed
# implementation can live in a conditional source set.
-keep class com.sendspin.tv.logging.CrashlyticsReporter {
    public <init>();
    public *;
}

# Activities / Services / Receivers / Providers — the framework instantiates
# these by fully-qualified name.
-keep class com.sendspin.tv.MainActivity
-keep class com.sendspin.tv.SettingsActivity
-keep class com.sendspin.tv.SpinVizApp
-keep class com.sendspin.tv.PlaybackService
-keep class com.sendspin.tv.BootReceiver
-keep class com.sendspin.tv.SendspinDreamService
-keep class com.sendspin.tv.capture.ThumbnailCaptureActivity

# ----- org.json (used for Loki push + Sendspin protocol) -----
# JSONObject / JSONArray use reflection when accessed from certain code paths.
-keep class org.json.** { *; }
-dontwarn org.json.**

# ----- OkHttp / Okio -----
# OkHttp uses platform-specific lookups. These are the standard keeps.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ----- Kotlin coroutines internals -----
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }
-keepclassmembernames class kotlinx.coroutines.** {
    volatile <fields>;
}

# ----- Compose / androidx.lifecycle -----
# ComposableLambda implementations are looked up by name by Compose tooling.
-keepclassmembers class * {
    @androidx.compose.runtime.Composable <methods>;
}
-keep class androidx.compose.runtime.** { *; }
-dontwarn androidx.compose.**

# ----- Firebase Crashlytics (when compiled in) -----
# The Crashlytics plugin injects its own keep rules, but Play Services + BOM
# reflection needs this fallback.
-keep class com.google.firebase.** { *; }
-dontwarn com.google.firebase.**
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.android.gms.**

# ----- Everything above is the minimum shrink-safe keeplist. R8 takes it from here. -----

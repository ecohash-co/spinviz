import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * versionCode + versionName resolution priority:
 *   1. -PspinvizVersionCode / -PspinvizVersionName from build.sh (preferred —
 *      git resolves on the host because the Docker builder only mounts the
 *      android-tv/ subdir, where the worktree's .git pointer is unreachable).
 *   2. In-process git via `exec` (works for direct gradle invocations from
 *      a host-side IDE that mounts the full repo).
 *   3. Hardcoded fallback (1, "0.2.0+dev") so the build never breaks on
 *      version detection alone.
 */
fun resolveVersionCode(): Int {
    val fromProp = (findProperty("spinvizVersionCode") as? String)?.toIntOrNull()
    if (fromProp != null && fromProp > 0) return fromProp
    return try {
        val out = ByteArrayOutputStream()
        exec {
            commandLine("git", "rev-list", "--count", "HEAD")
            standardOutput = out
            isIgnoreExitValue = true
        }
        out.toString().trim().toIntOrNull() ?: 1
    } catch (_: Throwable) { 1 }
}

fun resolveVersionName(): String {
    val fromProp = findProperty("spinvizVersionName") as? String
    if (!fromProp.isNullOrBlank()) return fromProp
    val sha = try {
        val out = ByteArrayOutputStream()
        exec {
            commandLine("git", "rev-parse", "--short=7", "HEAD")
            standardOutput = out
            isIgnoreExitValue = true
        }
        out.toString().trim().ifEmpty { "dev" }
    } catch (_: Throwable) { "dev" }
    return "0.2.0+git.$sha"
}

val appVersionName = resolveVersionName()
val appVersionCode = resolveVersionCode()

// Apply Firebase / Crashlytics only when google-services.json exists.
// This lets the repo build without Firebase credentials; once the maintainer drops
// in app/google-services.json, Crashlytics lights up automatically.
val hasFirebaseConfig: Boolean = file("google-services.json").exists()
if (hasFirebaseConfig) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
    logger.lifecycle("Firebase detected: Crashlytics enabled for :app")
} else {
    logger.lifecycle("Firebase not configured (app/google-services.json missing): Crashlytics disabled")
}

android {
    // namespace (source package for R/BuildConfig) deliberately stays
    // com.sendspin.tv — applicationId ≠ package. Only the Play-facing
    // applicationId moved to the Ecohash namespace (2026-07-20, pre-Play
    // migration; the old id was never published).
    namespace = "com.sendspin.tv"
    compileSdk = 36

    // Release signing, the companion app convention: keystore at <repo>/android-tv/
    // release.keystore (untracked — *.keystore is gitignored), credentials in
    // local.properties (untracked):
    //   RELEASE_STORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD
    // Env vars work as a fallback (CI). This is the Play *upload* key — Play
    // App Signing holds the real app signing key, so a lost upload key is
    // recoverable via the Play Console.
    signingConfigs {
        create("release") {
            val localProps = Properties()
            val localPropsFile = rootProject.file("local.properties")
            if (localPropsFile.exists()) {
                localProps.load(FileInputStream(localPropsFile))
            }
            storeFile = rootProject.file("release.keystore")
            storePassword = localProps.getProperty("RELEASE_STORE_PASSWORD", System.getenv("RELEASE_STORE_PASSWORD") ?: "")
            keyAlias = localProps.getProperty("RELEASE_KEY_ALIAS", System.getenv("RELEASE_KEY_ALIAS") ?: "spinviz")
            keyPassword = localProps.getProperty("RELEASE_KEY_PASSWORD", System.getenv("RELEASE_KEY_PASSWORD") ?: "")
        }
    }

    defaultConfig {
        applicationId = "co.ecohash.spinviz"
        minSdk = 28
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        // SendSpin server configuration
        buildConfigField("String", "SENDSPIN_HOST", "\"\"")
        buildConfigField("int", "SENDSPIN_PORT", "8928")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        // Surfaces firebase-config presence at runtime so SpinVizApp can decide
        // whether to bother loading the Crashlytics wrapper.
        buildConfigField("boolean", "FIREBASE_ENABLED", hasFirebaseConfig.toString())
    }

    // Debug builds also sign with the release key when it's available
    // (the companion app convention — one signature everywhere means sideload↔Play
    // updates never hit signature mismatches). Falls back to the default
    // debug keystore on machines without release.keystore/local.properties
    // so ./build.sh and ./test.sh stay green anywhere.
    val haveReleaseSigning =
        rootProject.file("release.keystore").exists() &&
            signingConfigs.getByName("release").storePassword?.isNotBlank() == true

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ""  // share the keystore+appId with release for now
            if (haveReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            // Shrink + optimize for Play Store uploads. Obfuscation OFF for the
            // first several releases so Crashlytics stack traces stay human.
            // Flip isObfuscationEnabled once we upload mapping.txt to Play Console.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // ABI matrix, deliberate: BOTH Sony BRAVIA targets are
            // armeabi-v7a-ONLY devices (32-bit userspace despite arm64
            // silicon — verified `ro.product.cpu.abilist=armeabi-v7a,armeabi`
            // on the kitchen VH2), so dropping 32-bit from the Play build
            // would orphan the very TVs this app was built for. Unlike
            // the companion app (whose third-party 32-bit deps were unaligned and got
            // its mixed-ABI uploads rejected), we compile every native lib
            // ourselves with ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON, so the
            // armv7 .so files are 16KB-aligned too. If Play Console still
            // rejects the 32-bit split, fall back to arm64-v8a-only here and
            // keep serving the Sonys via sideloaded debug builds.
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.8"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    sourceSets {
        // The Crashlytics wrapper references com.google.firebase.crashlytics.*,
        // so it only compiles when Firebase is on the classpath.
        getByName("main") {
            java.srcDirs(
                if (hasFirebaseConfig) listOf("src/main/firebase") else emptyList()
            )
        }
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    // Core Android
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-compose:1.8.2")

    // Compose
    implementation(platform("androidx.compose:compose-bom:2024.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-extended")

    // Lifecycle
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")

    // Media
    implementation("androidx.media:media:1.7.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Image loading
    implementation("io.coil-kt:coil-compose:2.5.0")

    // QR encoding for HA token pairing (Issue 6) — encode-only, no camera.
    implementation("com.google.zxing:core:3.5.3")

    // Local modules
    implementation(project(":common-logging"))
    implementation(project(":sendspin-core"))
    implementation(project(":visualizer-core"))
    implementation(project(":projectm-renderer"))

    // Firebase Crashlytics — only compiled against when google-services.json is present.
    if (hasFirebaseConfig) {
        implementation(platform("com.google.firebase:firebase-bom:33.5.1"))
        implementation("com.google.firebase:firebase-crashlytics-ktx")
        implementation("com.google.firebase:firebase-analytics-ktx")
    }

    // Debug
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
}

plugins {
    // AGP 8.9.1 + Gradle 8.11.1: minimum pair for compileSdk/targetSdk 36
    // (Play requires API 36) while keeping the bundle-level PAGE_ALIGNMENT_16K
    // flag (AGP >= 8.5.1 emits it). Same pair the companion app used in f717389. Keep
    // AGP/Gradle in lock-step with build.sh's GRADLE_VERSION when bumping.
    id("com.android.application") version "8.9.1" apply false
    id("com.android.library") version "8.9.1" apply false
    id("org.jetbrains.kotlin.android") version "1.9.22" apply false
    // Pure-JVM plugin for the shared sendspin-core-kotlin submodule (Wave 4).
    id("org.jetbrains.kotlin.jvm") version "1.9.22" apply false
    // Firebase plugins are declared at the root so :app can apply them
    // conditionally. They are only actually applied when google-services.json
    // is present — see app/build.gradle.kts.
    id("com.google.gms.google-services") version "4.4.2" apply false
    id("com.google.firebase.crashlytics") version "3.0.2" apply false
}

task<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}

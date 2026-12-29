// sendspin-core-kotlin — shared Sendspin correctness modules (Wave 4).
//
// PURE JVM ONLY: no Android APIs, no android.* imports, ever. This module is
// consumed as a git-submodule *source* Gradle module by both Kotlin clients
// (the companion app tablet app, SpinViz Android TV app), so it must compile with
// whichever Kotlin/AGP toolchain each consumer pins. Plugin versions are
// deliberately unversioned here — they resolve from the consumer build.
//
// Consumers include it in settings.gradle(.kts) as:
//   include(":sendspin-core-kotlin")
//   project(":sendspin-core-kotlin").projectDir = file("<submodule path>")
plugins {
    kotlin("jvm")
    `java-library`
}

// One toolchain for both Java and Kotlin compilation — a split (e.g. java 11 /
// kotlin 17) fails AGP's JVM-target validation in the consumer builds.
kotlin {
    jvmToolchain(17)
}

dependencies {
    // StateFlow for observable sync state. Consumers already ship coroutines;
    // Gradle resolves version conflicts upward.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")

    // X25519 + ChaCha20-Poly1305 for Noise_KKpsk2. JCA cannot do this on the
    // TVs: KeyFactory "X25519" and java.security.spec.XECPrivateKeySpec only
    // arrive at API 33, and the Bravias are API 31. BC works at every API
    // level we ship to. Resolve BC classes directly; do not register it as a
    // JCA provider (Android already ships a stripped ancient "BC").
    api("org.bouncycastle:bcprov-jdk18on:1.78.1")

    testImplementation("junit:junit:4.13.2")
    // The vector walker only needs a JSON reader; org.json ships with the
    // Android JDK but not the host JVM, so declare it for tests alone.
    testImplementation("org.json:json:20240303")
}

tasks.withType<Test> {
    useJUnit()
}

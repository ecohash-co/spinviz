plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sendspin.core"
    compileSdk = 36

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            // Android stubs (e.g. android.util.Log) default to throwing on the JVM.
            // Return default values instead so SpinLog wrappers don't blow up tests.
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    api(project(":common-logging"))
    // Shared cross-client correctness modules (Wave 4) — canonical Kalman
    // time filter etc. Fix bugs THERE, not by forking copies back here.
    api(project(":sendspin-core-kotlin"))
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.annotation:annotation:1.7.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    // Real org.json impl (Android ships only stubs on the unit-test JVM).
    testImplementation("org.json:json:20231013")
}

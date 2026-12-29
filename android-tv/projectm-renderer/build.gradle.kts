plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sendspin.projectm"
    compileSdk = 36
    // Pin the NDK: ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES (16KB alignment, see
    // below) needs r27+, and both r26/r27 are installed in sendspin-builder —
    // don't let an AGP default silently pick the wrong one.
    ndkVersion = "27.0.12077973"

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_shared"
                // 16KB page-size alignment for the JNI bridge lib (Play
                // Console rejects unaligned uploads). NDK r27 flag; r28+
                // makes it the default — but it only covers 64-bit ABIs, so
                // the explicit max-page-size linker flag aligns armeabi-v7a
                // too (the Sony BRAVIA targets are armv7-only). The prebuilt
                // libprojectM .so files get the same pair in
                // build-projectm.sh.
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                arguments += "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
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
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation(project(":visualizer-core"))
    implementation(project(":common-logging"))
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.annotation:annotation:1.7.1")
    // Exposed via ExtractionState StateFlow (PresetExtractor.state) so the UI
    // can render an extraction loading indicator — hence `api`, not `implementation`.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    testImplementation("junit:junit:4.13.2")
}

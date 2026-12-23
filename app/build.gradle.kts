import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Optional release keystore. If keystore/release.jks (+ keystore/keystore.properties) is present,
// release builds are signed with it; otherwise they fall back to the debug key so the frames can
// still self-update in place with no reinstall. The keystore dir is gitignored — never committed.
val releaseKeystore = rootProject.file("keystore/release.jks")

android {
    namespace = "com.adam.photoframe"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.adam.photoframe"
        minSdk = 24
        targetSdk = 30
        versionCode = 10
        versionName = "1.07.2"
        // RK3326 frames are 32-bit ARM
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    signingConfigs {
        if (releaseKeystore.exists()) {
            create("release") {
                val props = Properties().apply {
                    FileInputStream(rootProject.file("keystore/keystore.properties")).use { load(it) }
                }
                storeFile = releaseKeystore
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (releaseKeystore.exists()) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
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
        viewBinding = true
    }
    lint {
        // Personal, sideloaded app (never Play Store). targetSdk 30 is intentional for the old
        // frames (keeps legacy external-storage behavior), so this Play-only check is noise.
        disable += "ExpiredTargetSdkVersion"
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // Image loading + caching, handles large photos and EXIF rotation
    implementation("io.coil-kt:coil:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    // On-device face detection (offline, bundled model) for Ken Burns framing
    implementation("com.google.mlkit:face-detection:16.1.7")

    // JVM unit tests (the AirPlay TS muxer is pure-JVM and validated here against ffprobe).
    testImplementation("junit:junit:4.13.2")

    // AirPlay 2 sender crypto: ChaCha20-Poly1305 (javax only has it on API 28+, minSdk is 24), plus a
    // dependable SRP/HKDF primitive set. Android-safe BouncyCastle build (jdk15to18).
    implementation("org.bouncycastle:bcprov-jdk15to18:1.78.1")
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val youtubedlAndroid = "0.17.4"

android {
    namespace = "com.swiftload.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.swiftload.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 10
        versionName = "3.3.0"
    }

    // One APK per phone CPU type keeps the file small (yt-dlp + Python + FFmpeg are bundled).
    // Most modern phones need the "arm64-v8a" APK.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    signingConfigs {
        create("swiftload") {
            storeFile = file("swiftload.jks")
            storePassword = "swiftload123"
            keyAlias = "swiftload"
            keyPassword = "swiftload123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Fixed key so new versions install as updates (no uninstall needed).
            signingConfig = signingConfigs.getByName("swiftload")
        }
    }

    // Required by youtubedl-android: native binaries must be extracted on install.
    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = false }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Thumbnails in the download list / share pop-up
    implementation("io.coil-kt:coil:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0") // video frames in the Junk Cleaner lists

    // Download scheduler (night bundle / pick a time / Wi-Fi): survives restarts and reboots
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // real JSON in JVM unit tests (Android's is only a stub there)

    // Private vault: fingerprint unlock, auto-lock when the app goes to the background, password-protected backup .zip
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0") // swipe between photos in the vault viewer
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("net.lingala.zip4j:zip4j:2.11.5")

    // Ads: Google AdMob + UMP consent (all ad IDs are in AdsManager.kt)
    implementation("com.google.android.gms:play-services-ads:23.6.0")
    implementation("com.google.android.ump:user-messaging-platform:3.0.0")

    // Tabs are fragments inside one MainActivity
    implementation("androidx.fragment:fragment-ktx:1.8.5")

    // Built-in video + music player (background music with notification controls)
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")

    // yt-dlp engine (TikTok, Instagram, Facebook, X, 1000+ sites; YouTube extractors switched off) + FFmpeg
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid")
}

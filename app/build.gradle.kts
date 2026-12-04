plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wave.music"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.wave.music"
        minSdk = 26
        targetSdk = 34
        versionCode = 20
        versionName = "2.0"
    }
    // Same signing key on every build, so a new APK installs over the old one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("wave-debug.keystore")
            storePassword = "wavepass123"
            keyAlias = "wave"
            keyPassword = "wavepass123"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
    // yt-dlp runs locally inside the app; no conversion website or browser needed.
    implementation("dev.ffmpegkit-maintained:yt-dlp-android:2.0.2")
    // yt-dlp downloads the source audio; FFmpeg encodes it as MP3 locally.
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-audio:8.1.7")
}

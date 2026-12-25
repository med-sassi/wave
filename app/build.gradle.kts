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
        versionCode = 59
        versionName = "3.17.3"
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
        release { isMinifyEnabled = false }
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
}

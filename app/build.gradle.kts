plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.anlik.ceviri"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.anlik.ceviri"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
    }
    // Sabit imza: yeni sürümler eskisinin üstüne kurulabilsin
    signingConfigs {
        getByName("debug") {
            storeFile = file("sabit.keystore")
            storePassword = "anlikceviri"
            keyAlias = "ceviri"
            keyPassword = "anlikceviri"
        }
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")   // cihaz içi OCR (model APK içinde)
    implementation("com.google.mlkit:translate:17.0.3")          // internetsiz yedek çeviri
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
}

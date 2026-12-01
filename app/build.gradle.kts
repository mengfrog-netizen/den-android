plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.den"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.den"
        minSdk = 31
        targetSdk = 35
        versionCode = 20
        versionName = "1.3"
        ndk { abiFilters += "arm64-v8a" } // modern phones only; keeps the APK small
    }

    // Fixed debug key so every GitHub build can install over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("den-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("debug") }
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // On-device LLM runtime (Gemma 4)
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1") // 0.20.0 needs Java 25 tooling
    // Instant on-device translation for Game Mode
    implementation("com.google.mlkit:translate:17.0.3")
    // On-device text reading for Game Mode OCR (models delivered by Google Play services, keeps the APK small)
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.1")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-chinese:16.0.1")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-japanese:16.0.1")
}

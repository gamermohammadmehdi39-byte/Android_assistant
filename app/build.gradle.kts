plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.voskassistant"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.voskassistant"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    androidResources {
        // Keep Vosk binary model files uncompressed if bundled in assets/model-en-in
        noCompress += listOf("mdl", "fst", "conf", "int", "mat", "stats", "dubm", "ie")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("com.google.android.material:material:1.12.0")

    // Offline speech recognition
    implementation("com.alphacephei:vosk-android:0.3.47")

    // Offline on-device LLM inference
    implementation("com.google.mediapipe:tasks-genai:0.10.22")

    // Kotlin coroutines for background work
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}

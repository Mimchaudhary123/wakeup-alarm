plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wakeup.alarm"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.wakeup.alarm"
        minSdk = 26
        targetSdk = 33
        versionCode = 16
        versionName = "16"
    }

    // Fixed signing key so every new build can be installed OVER the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Face detection for the "Face check" stop task (the model is inside the app, no internet needed).
    implementation("com.google.mlkit:face-detection:16.1.7")
}

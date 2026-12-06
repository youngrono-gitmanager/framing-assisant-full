// app/build.gradle.kts  — module-level
// Root project needs: AGP 8.5.x, Kotlin 1.9.24 (plugins: com.android.application, org.jetbrains.kotlin.android)
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.framingassistant"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.framingassistant"
        minSdk = 30            // Android 11: matches the Galaxy A02, lets us skip storage permissions (scoped storage)
        targetSdk = 30
        versionCode = 1
        versionName = "0.1-poc"
        // Ship only the ABIs this class of device uses -> smaller APK / ML Kit native libs
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // ML Kit on-device object detection (bundled model: works offline, no Play Services model download)
    implementation("com.google.mlkit:object-detection:17.0.2")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")   // ComponentActivity + permission contracts
}

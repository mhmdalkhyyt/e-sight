plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("app.cash.paparazzi")
}

android {
    namespace = "se.esight.probe"
    compileSdk = 35

    defaultConfig {
        applicationId = "se.esight.probe"
        minSdk = 33
        targetSdk = 35
        versionCode = 10
        versionName = "0.10-spike"
        ndk { abiFilters += "arm64-v8a" }
    }

    // Throw-away test key so every build installs over the previous one.
    // It protects nothing; never use it for a real release.
    signingConfigs {
        create("spike") {
            storeFile = file("spike-test.keystore")
            storePassword = "android"
            keyAlias = "spike"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("spike") }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("spike")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    androidResources { noCompress += "tflite" }

    packaging {
        jniLibs {
            // QNN needs its libraries extracted to nativeLibraryDir (skel lookup).
            useLegacyPackaging = true
            // Keep only the Hexagon v73 (Snapdragon 8 Gen 2, Galaxy S23) NPU files.
            excludes += listOf(
                "**/libQnnHtpV68*", "**/libQnnHtpV69*", "**/libQnnHtpV75*",
                "**/libQnnHtpV79*", "**/libQnnHtpV81*", "**/libQnnHtpV85*",
                "**/libQnnDsp*", "**/libQnnGpu.so",
            )
        }
    }
}

dependencies {
    val camerax = "1.4.1"
    // Shared with the PC runner: decode, decisions, bearings, wire format, settings (kotlin/core).
    implementation("se.esight:core:1.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-gpu:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-gpu-api:2.16.1")
    implementation("com.qualcomm.qti:qnn-litert-delegate:2.53.0")
    implementation("com.qualcomm.qti:qnn-runtime:2.53.0")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

// PC runner: puts video clips (or phone traces) through the shared core, no window. See kotlin/README.md.
plugins {
    kotlin("jvm")
    application
}

// Java 17 bytecode, like the phone app; builds with any JDK 17 or newer.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val javacpp = "1.5.11"
// Native video decoding for the platforms we run the simulator on.
val platforms = listOf("windows-x86_64", "linux-x86_64", "macosx-arm64", "macosx-x86_64")

dependencies {
    implementation(project(":core"))
    implementation("org.json:json:20250517")
    implementation("com.microsoft.onnxruntime:onnxruntime:1.20.0")
    implementation("org.bytedeco:javacv:$javacpp") {
        // Only FFmpeg is used; skip OpenCV, FlyCapture and the other camera SDK bindings.
        exclude(group = "org.bytedeco", module = "opencv")
        exclude(group = "org.bytedeco", module = "openblas")
        exclude(group = "org.bytedeco", module = "flycapture")
        exclude(group = "org.bytedeco", module = "libdc1394")
        exclude(group = "org.bytedeco", module = "libfreenect")
        exclude(group = "org.bytedeco", module = "libfreenect2")
        exclude(group = "org.bytedeco", module = "librealsense")
        exclude(group = "org.bytedeco", module = "librealsense2")
        exclude(group = "org.bytedeco", module = "videoinput")
        exclude(group = "org.bytedeco", module = "artoolkitplus")
        exclude(group = "org.bytedeco", module = "flandmark")
        exclude(group = "org.bytedeco", module = "leptonica")
        exclude(group = "org.bytedeco", module = "tesseract")
    }
    implementation("org.bytedeco:ffmpeg:7.1-$javacpp")
    implementation("org.bytedeco:javacpp:$javacpp")
    for (p in platforms) {
        runtimeOnly("org.bytedeco:ffmpeg:7.1-$javacpp:$p")
        runtimeOnly("org.bytedeco:javacpp:$javacpp:$p")
    }
}

application {
    applicationName = "esight-sim"
    mainClass.set("se.esight.sim.MainKt")
    applicationDefaultJvmArgs = listOf("-Xmx1g", "-Djava.awt.headless=true")
}

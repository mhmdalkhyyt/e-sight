// The shared decision code. Pure Kotlin/JVM, no dependencies, so Android and the PC use the same jar.
plugins {
    kotlin("jvm")
}

group = "se.esight"
version = "1.0"

// Java 17 bytecode, like the phone app; builds with any JDK 17 or newer.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}

tasks.test {
    // The detection-link test vectors live with the Pi code; read them from there so both sides test the same bytes.
    systemProperty("esight.vectors", rootProject.file("../code/link/vectors.json").absolutePath)
}

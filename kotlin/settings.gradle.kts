// Shared Kotlin code for e-sight: `core` is the one "brain" used by both the phone app
// (spikes/phone-probe pulls it in with includeBuild) and the PC simulator (`sim`).
// Plain JVM build: no Android SDK needed to build or run the simulator.
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
rootProject.name = "esight-kotlin"
include(":core", ":sim")

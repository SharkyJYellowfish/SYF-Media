import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/**
 * Kotlin/JVM Compose desktop applet. Kotlin owns this view, its controls,
 * input, and state. Standalone proof and WPF-embedded HWND modes share AppletView.
 */
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.jetbrains.compose)
    application
}

// Class files stay on Java 11. A newer JVM can still run the installed distribution.
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

// Same 11 bytecode target as the Java compatibility block.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

// installDist entry. The host starts this class from the distribution's lib directory.
application {
    mainClass.set("com.screamingyellowfish.media.applet.desktop.MainKt")
}

dependencies {
    implementation(project(":engine-core"))
    implementation(project(":engine-desktop"))
    implementation(libs.kotlinx.serialization.json)
    implementation(compose.desktop.currentOs)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    // vlcj-natives brings jna-jpms 5.16.0. This module already uses jna 5.17.0.
    // Keep that single pair so the libvlc binding and the existing Win32 JNA
    // calls do not load two copies of com.sun.jna.
    implementation("uk.co.caprica:vlcj:4.12.1") {
        exclude(group = "net.java.dev.jna", module = "jna-jpms")
        exclude(group = "net.java.dev.jna", module = "jna-platform-jpms")
    }
    testImplementation(libs.junit)
}

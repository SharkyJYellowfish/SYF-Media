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

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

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
    testImplementation(libs.junit)
}

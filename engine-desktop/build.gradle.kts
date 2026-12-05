/**
 * Stdin/stdout protocol process. The WPF host does not launch it; applet-desktop
 * depends on this project for the JSON types. Main class is the file-level main.
 */
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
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
    mainClass.set("com.screamingyellowfish.media.engine.desktop.MainKt")
}

dependencies {
    implementation(project(":engine-core"))
    implementation(libs.kotlinx.serialization.json)
}

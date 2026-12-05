/**
 * Root build. Plugins are declared here and applied in the modules so the Android
 * app, engine JVM libraries, and Compose desktop applet can select what they need.
 * Versions live in gradle/libs.versions.toml.
 */
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.jetbrains.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
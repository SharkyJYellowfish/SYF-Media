/**
 * Names the build SYF Media and includes the Android app, the shared engine,
 * the unused stdin protocol process, and the Compose desktop applet.
 * Foojay supplies JVM toolchains. Module scripts do not add repositories.
 */
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "SYF Media"
include(":app")
include(":engine-core")
include(":engine-desktop")
include(":applet-desktop")

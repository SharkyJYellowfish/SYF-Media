# SYF-Media
Android and Android Auto media player with extensible providers

## Desktop build

Open `desktop/SyfMedia.DesktopHost.sln` in Visual Studio 2022. The solution contains the WPF host and a separate project, **SYF-Media Kotlin / Gradle** (`desktop/SyfMedia.Kotlin.msbuildproj`).

Building the host builds that project first. It runs the repository wrapper:

`gradlew.bat :applet-desktop:installDist`

Gradle builds `engine-core`, `engine-desktop`, and `applet-desktop` through their existing dependencies, and writes the applet to `applet-desktop/build/install/applet-desktop`. The host launches the jars in that distribution's `lib` directory. Tests are not part of this build, and the Android app is not a desktop build task.

A normal Build lets Gradle skip tasks that are already up to date. Rebuild cleans the three desktop module `build` directories and installs the applet again. Clean only removes those directories.

Visual Studio must build out-of-date projects before F5, and must not launch after a failed build. See `docs/desktop-setup.md`.

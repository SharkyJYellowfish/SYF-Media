# SYF-Media

SYF-Media is a media-player project from Screaming Yellow Fish. Its current working implementation is a Windows desktop Web Radio player with a custom Kotlin interface embedded in a WPF host.

The desktop application provides a working environment for developing and testing the interface, playback, directory access, and diagnostics.

## Current state

The desktop Web Radio implementation has passed focused automated tests, distribution builds, and manual acceptance testing.

Implemented features include:

- Country and station-directory browsing with progressive station loading.
- Directory retry and recovery after failed requests.
- Station names, country/language information, genre tags, and station logos.
- Shared background logo requests, disk caching, and a decoded-image session cache.
- Character navigation through the leading characters present in station names.
- Press-and-hold character stepping at five characters per second.
- Release-to-jump navigation to the first matching station.
- Leading-space navigation displayed as `SPC`.
- Top and bottom controls for navigating the station list.
- Station count beneath the navigation controls.
- Animated playback indicators.
- Now Playing with station information, stream metadata, and artwork where available.
- Previous/next station, mute, and volume controls.
- Initialization feedback with three pulsing dots, a countdown, and a 44-second initialization timeout.
- A separate stream-opening recovery window with up to five attempts.
- Visible initialization and connection-failure states.
- Return-to-list positioning centered on the playing station.
- Playing-station positioning when reopening its country.
- Automatic return to Now Playing after 20 seconds of station-list inactivity while playback is active.
- Consistent header return-arrow sizing.
- Diagnostics in the application pane, session logs, and Visual Studio output.

Selecting the station already playing returns to Now Playing without restarting the stream. Browsing and returning between screens preserves playback.

## Repository structure

| Path | Responsibility |
|---|---|
| `desktop/SyfMedia.DesktopHost/` | Windows WPF host, child-process management, engine communication, and native-window hosting. |
| `applet-desktop/` | Kotlin Compose desktop interface, playback, artwork loading, and desktop station-directory integration. |
| `engine-core/` | Shared models, navigation, country data, and station-catalog state. |
| `engine-desktop/` | JSON protocol types and command processing used by the desktop integration; also contains a standalone protocol entry point. |
| `app/` | Android application module, currently a template shell. |
| `docs/` | Project documentation and supporting material. |

Production Kotlin sources and tests reside in their modules’ `src/main/` and `src/test/` trees. Android also has instrumented tests under `src/androidTest/`.

Kotlin source documentation describes architecture, function contracts, properties, resource ownership, threading, cancellation, retries, and navigation behavior.

## Desktop architecture

The WPF host launches the Kotlin/JVM applet process and embeds its native window inside the desktop application.

The host and applet communicate through a line-oriented protocol over standard input and output. Kotlin owns the custom interface and playback behavior.

Desktop audio playback uses vlcj and an installed VLC runtime. VLC is not bundled with the application.

The desktop implementation separates:

- Navigation and station-catalog state.
- Native audio-session ownership and playback recovery.
- Station-logo resolution and decoded-image caching.
- Track metadata and album-artwork lookup.
- UI updates, background work, and diagnostics.

## Development requirements

The desktop development environment uses:

- Windows.
- Visual Studio 2022 with .NET 9 desktop development support.
- A suitable JDK for the repository’s Gradle and Kotlin toolchain.
- The repository’s Gradle wrapper.
- An installed VLC runtime compatible with the desktop JVM architecture.

The validated build environment used Gradle 9.6.0. Consult the Gradle wrapper configuration and module build files for the project’s configured versions.

## Build

Run these commands from the repository root.

Build the WPF host:

```bash
dotnet build -c Debug desktop/SyfMedia.DesktopHost/SyfMedia.DesktopHost.csproj
```

Build the desktop applet distribution:

```bash
./gradlew :applet-desktop:installDist
```

The installed applet distribution is written beneath:

```text
applet-desktop/build/install/applet-desktop/
```

Restart a running desktop host after rebuilding the applet to load the updated implementation.

## Verification

Focused automated tests cover playback initialization, failure handling, recovery, timeout ownership, directory behavior, character navigation, list positioning, artwork loading, and offscreen rendering.

Run the desktop applet test suite:

```bash
./gradlew :applet-desktop:test
```

Run the shared engine tests:

```bash
./gradlew :engine-core:test
```

Some artwork checks require explicit live-network opt-in. Offscreen rendering and fake-session tests do not establish native VLC behavior or replace live application testing.

## Branch workflow

The custom UI development line uses:

| Branch | Purpose |
|---|---|
| `master-custom-ui` | Tested release baseline. |
| `dev-custom-ui` | Integration branch for custom UI development. |
| Feature branches | Scoped implementation and fixes. |

Changes follow this sequence:

1. Develop on a feature branch.
2. Build and run appropriate automated checks.
3. Perform manual acceptance testing.
4. Commit and push the feature branch.
5. Open a PR from the feature branch into `dev-custom-ui`.
6. Promote accepted development work through a PR from `dev-custom-ui` into `master-custom-ui`.

Git operations are performed explicitly by the repository owner. Cursor development tasks do not perform Git operations.

## Planned product paths

SYF-Media is being developed with three product paths in mind:

1. Windows desktop player.
2. Android phone player with standard Android Auto media integration.
3. A custom in-car display implementation investigating access to the drawing surface through Car App APIs.

The Android and custom in-car paths remain future work. Shared-code extraction will be evaluated when Android implementation begins, using the requirements of the working implementations.

## Deferred work

### Browsing and interface

- Search with filtering as the user types.
- “Contains” and “starts with” title matching.
- Functional A–Z, Z–A, and Genre sorting.
- Country-page arrow and character navigation.
- An expandable touch scrollbar.
- Favorites and saved-station behavior.
- Settings and More dialogs.
- An optional filter for stations with genre information.
- Further icon, fallback-image, and selection-highlight refinement.

The sort selector currently changes its caption; station reordering is not implemented.

### Artwork and metadata

- Broader background station-logo retrieval, including stations outside the viewport.
- Further investigation of missing logos and source quality.
- Reassessment of decoded-image cache sizing.
- Improved track-artwork updates for alternating or marquee-style stream metadata.

### Additional sources

- Amazon Music library browsing and playback.
- iHeart integration.
- SiriusXM station browsing and playback.

These integrations are exploratory and are not current capabilities.

## Known limitations

- Station-directory metadata and logo availability vary by station.
- Album-artwork matching depends on the metadata supplied by the stream and external catalog availability.
- Native initialization and playback involve operations that may block. A displayed timeout does not establish that the underlying native operation has terminated.
- Timeout ownership is covered by controlled tests; native stop/open overlap still requires live validation.
- The Android application does not yet provide the desktop player’s functionality.
- Custom vehicle-surface rendering remains an investigation.
## Desktop build

Open `desktop/SyfMedia.DesktopHost.sln` in Visual Studio 2022. The solution contains the WPF host and a separate project, **SYF-Media Kotlin / Gradle** (`desktop/SyfMedia.Kotlin.msbuildproj`).

Building the host builds that project first. It runs the repository wrapper:

`gradlew.bat :applet-desktop:installDist`

Gradle builds `engine-core`, `engine-desktop`, and `applet-desktop` through their existing dependencies, and writes the applet to `applet-desktop/build/install/applet-desktop`. The host launches the jars in that distribution's `lib` directory. Tests are not part of this build, and the Android app is not a desktop build task.

A normal Build lets Gradle skip tasks that are already up to date. Rebuild cleans the three desktop module `build` directories and installs the applet again. Clean only removes those directories.

Visual Studio must build out-of-date projects before F5, and must not launch after a failed build. See `docs/desktop-setup.md`.

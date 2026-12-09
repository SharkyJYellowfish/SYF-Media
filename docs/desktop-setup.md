# Desktop host setup

The desktop host is a WPF window that launches the Kotlin engine as a separate JVM process. Gradle is used to build that process. It is not on the path the window uses to talk to the engine.

Shared engine behavior lives in `engine-core`, in `Engine.execute`. That module is a plain Kotlin/JVM library. It does not reference Android, the WPF UI, or stdin/stdout. `engine-desktop` is the console process: it reads one JSON object per line, calls `engine-core`, and writes one JSON object per line. `desktop/SyfMedia.DesktopHost` is the WPF application. It starts Java, sends requests, and shows the reply. The generated Android app is unchanged and does not reference these modules yet.

`engine-core` and `engine-desktop` compile to Java 11 bytecode, the same target as the Android app, so the library can be reused there later. The desktop process runs on the Studio JBR 25.

## Launch configuration

Machine-specific paths stay in `desktop/SyfMedia.DesktopHost/launch-settings.json`. That file is gitignored. The tracked template is `launch-settings.example.json`.

This machine's local file points Java at:

`D:\Program Files\Android\Android Studio1\jbr\bin\java.exe`

and the engine classpath directory at:

`engine-desktop\build\install\engine-desktop\lib`

The host searches upward from the executable directory, then from the current directory, for `launch-settings.json`. Recreate the local file from a fresh clone with:

```powershell
cd "D:\Src\Screaming Yellow Fish\SYF-Media"
Copy-Item "desktop\SyfMedia.DesktopHost\launch-settings.example.json" "desktop\SyfMedia.DesktopHost\launch-settings.json"
```

Then set `javaExecutable` and `engineLibDirectory`. Do not change the user or system `JAVA_HOME` or `PATH` for the host. The window reads the Java path from `launch-settings.json`.

Gradle still needs a JDK 25. This shell assignment is local to that terminal:

```powershell
cd "D:\Src\Screaming Yellow Fish\SYF-Media"
$env:JAVA_HOME = "D:\Program Files\Android\Android Studio1\jbr"
```

## Build

The WPF project references `desktop/SyfMedia.Kotlin.msbuildproj`. In Solution Explorer that project is **SYF-Media Kotlin / Gradle**, under the `desktop` folder, next to the host. It is a build project, not a solution folder.

Visual Studio Build, Rebuild, and a normal build-before-F5 run MSBuild. MSBuild builds the Kotlin project, then the host. A direct build of the host project does the same, because the reference is in the `.csproj` rather than only in the solution:

```powershell
dotnet build "desktop\SyfMedia.DesktopHost\SyfMedia.DesktopHost.csproj"
```

The Kotlin project runs the repository wrapper from the repository root:

```text
gradlew.bat :applet-desktop:installDist --console=plain
```

`installDist` builds `applet-desktop` and, through the existing Gradle graph, `engine-core` and `engine-desktop`. It writes:

`applet-desktop\build\install\applet-desktop`

The host's `appletLibDirectory` must be that directory's `lib` folder. Debug and Release both install this production distribution. The command does not compile or run tests, and it does not build the Android application.

Gradle decides which tasks actually run. An unchanged build prints `UP-TO-DATE` for tasks whose inputs are current. A missing `install` directory is an output Gradle must create again. A normal Build does not clean first.

Rebuild cleans `engine-core`, `engine-desktop`, and `applet-desktop` `build` directories, then runs `installDist`. Clean stops after those three directories. It does not clean the Android app or the Gradle cache.

Both projects set `DisableFastUpToDateCheck`. Visual Studio otherwise tracks only the host's C# inputs and can skip MSBuild after a Kotlin edit. With the shortcut off, every requested build reaches Gradle, and Gradle performs the incremental check. Design-time and IntelliSense builds do not run the wrapper.

The Kotlin project imports `Microsoft.Managed.DesignTime.targets` from the Visual Studio MSBuild directory when that file is present. The project system requires it to open an `.msbuildproj`. The dotnet SDK does not ship that file, so command-line builds skip the import. The import does not compile C# or produce an assembly.

The wrapper path is resolved from the project file. Paths with spaces are quoted. The project does not set `JAVA_HOME` or a Gradle cache directory. The process that starts Visual Studio or `dotnet` must already be able to run the wrapper.

`dotnet build` of the solution prints NU1503 while restore skips this project. It has no NuGet packages. The warning does not skip the Gradle build.

In Visual Studio, use **Tools > Options > Projects and Solutions > Build And Run**:

- **On Run, when projects are out of date:** Always build. Prompt to build also works if the prompt is accepted. Never build skips the Gradle project and can start the previously installed applet.
- **On Run, when build or deployment errors occur:** Do not launch. Prompt to launch can start the old host after Gradle has failed.

These are user options. The repository does not change them.

## Diagnostics during logo retrieval

The session log under `%LOCALAPPDATA%\ScreamingYellowFish\SYF-Media\logs` keeps every accepted diagnostic line. The Engine Diagnostics list does not. It is a virtualized list bound to one collection and keeps the newest 10,000 rows. When the pane falls behind, it keeps at most 2,000 lines waiting, drops the oldest of those, and shows the omission count above the list. The session log still has the omitted lines.

A visible list applies at most 100 rows per pass, or fewer if that pass exceeds about 4 ms, and waits about 50 ms before the next pass. A hidden list applies at most 500 rows on the same 4 ms budget and waits about 250 ms. One pass is scheduled at a time, below input priority. Opening the tab continues in those visible chunks. It does not copy the whole backlog in one step. The list follows the end only when the user is already there and has not selected rows. Ctrl+C copies the selected rows in the order they were accepted. A selected row that ages out of the 10,000 is not kept.

Debugger output is a separate queue of 256 lines. A full queue skips debugger copies only, records that skip in the session log, and does not block the stderr reader. Closing the window waits up to one second for the debugger queue to finish.

## Profiling

Set `SYF_PROFILE=1` and an optional `SYF_PROFILE_LABEL` before launching. The host and the applet then write JSON Lines summaries under the same logs directory, about every five seconds. Those summaries are not copied into the diagnostics list. Unset `SYF_PROFILE` to turn this off. The procedure, the cache paths, and the comparison script are in [profile-baseline.md](profile-baseline.md).

## Launch the host

From a terminal:

```powershell
cd "D:\Src\Screaming Yellow Fish\SYF-Media"
dotnet run --project "desktop\SyfMedia.DesktopHost\SyfMedia.DesktopHost.csproj"
```

From Visual Studio 2022, open:

`desktop\SyfMedia.DesktopHost.sln`

Start Engine, then Ping. Stop Engine closes the engine stdin and waits for the process to exit. Closing the window does the same. Request and response stay in their read-only boxes. Diagnostics is a virtualized list.

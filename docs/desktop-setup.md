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

## Build the Kotlin distribution

```powershell
cd "D:\Src\Screaming Yellow Fish\SYF-Media"
$env:JAVA_HOME = "D:\Program Files\Android\Android Studio1\jbr"
.\gradlew.bat :engine-core:build :engine-desktop:installDist
```

## Build the WPF host

The project targets `net9.0-windows`, which the installed .NET SDK 9.0.314 and Visual Studio 2022 can build.

```powershell
cd "D:\Src\Screaming Yellow Fish\SYF-Media"
dotnet build "desktop\SyfMedia.DesktopHost.sln"
```

## Launch the host

From a terminal:

```powershell
cd "D:\Src\Screaming Yellow Fish\SYF-Media"
dotnet run --project "desktop\SyfMedia.DesktopHost\SyfMedia.DesktopHost.csproj"
```

From Visual Studio 2022, open:

`desktop\SyfMedia.DesktopHost.sln`

Start Engine, then Ping. Stop Engine closes the engine stdin and waits for the process to exit. Closing the window does the same. Request, response, and diagnostic output stay in the three read-only boxes.

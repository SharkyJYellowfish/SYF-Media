using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Host tracing entry point. Each event is written to Engine Diagnostics, a
/// session log under local AppData, and the attached debugger. Kotlin stderr is
/// the applet's only sink; this host forwards those lines to the same three
/// destinations.
/// </summary>
/// <remarks>
/// Visual Studio's managed debugger, which is what this WPF host uses unless
/// native debugging is turned on, displays <see cref="Debugger.Log"/>. It does
/// not display <c>OutputDebugStringW</c>. <see cref="WriteToDebugger"/> follows
/// <see cref="DefaultTraceListener"/>: <see cref="Debugger.Log"/> when a managed
/// logger is listening, and <c>OutputDebugStringW</c> otherwise. One line is sent
/// to one of those sinks, in Debug and Release.
/// The session log is written on the caller before either the debugger or the
/// pane runs. Debugger delivery is a separate thread with a queue of
/// <see cref="DebuggerQueueCapacity"/> lines. When that queue is full, the oldest
/// pending debugger line is not kept, a session-log notice records the skip, and
/// the caller does not wait. <see cref="ReleaseDebugger"/> runs at host shutdown,
/// gives the debugger thread one second to finish, and records any lines still
/// unsent. The diagnostics pane is not on this path.
/// </remarks>
internal static class HostTrace
{
    public static readonly string SessionId = Guid.NewGuid().ToString("N")[..8];

    /// <summary>
    /// Startup, warmup, embedding, sizing, and handshake diagnostics.
    /// 0 emits nothing. Set this to 1 in this source file and rebuild the host to enable.
    /// The applet has its own <c>startupTraceLevel</c>. Protocol lines are not gated here.
    /// Profile path announcements use this same gate. <c>SYF_PROFILE</c> files still write.
    /// </summary>
    internal static int StartupTraceLevel;

    /// <summary>
    /// Navigation diagnostics. 0 emits nothing. Set this to 1 in this source file and rebuild the host to enable.
    /// The applet has its own <c>navigationTraceLevel</c>.
    /// </summary>
    internal static int NavigationTraceLevel;

    /// <summary>
    /// Emits <paramref name="message"/> when <see cref="StartupTraceLevel"/> is positive.
    /// The supplier is not called when the control is off.
    /// </summary>
    internal static void TraceStartup(Func<string> message)
    {
        if (StartupTraceLevel <= 0)
        {
            return;
        }

        Event("host", message());
    }

    /// <summary>
    /// Emits <paramref name="message"/> when <see cref="NavigationTraceLevel"/> is positive.
    /// The supplier is not called when the control is off.
    /// </summary>
    internal static void TraceNavigation(Func<string> message)
    {
        if (NavigationTraceLevel <= 0)
        {
            return;
        }

        Event("host", message());
    }

    private static readonly object Gate = new();
    private static readonly Encoding Utf8 = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);
    private static readonly List<string> Backlog = new();
    private static Stopwatch _clock = Stopwatch.StartNew();
    private static int _attempt;
    private static Action<string>? _lineReady;

    /// <summary>Debugger copies waiting to be written. The session log is not limited by this.</summary>
    private const int DebuggerQueueCapacity = 256;

    private static readonly BlockingCollection<string> DebuggerQueue = new(DebuggerQueueCapacity);
    private static readonly Thread DebuggerThread = StartDebuggerThread();
    private static int _debuggerDropped;

    /// <summary>Debugger copies skipped because the queue was full. The session log kept them.</summary>
    internal static int DebuggerDropped => Volatile.Read(ref _debuggerDropped);
    private static int _debuggerClosed;
    private static readonly string LogPath = CreateLogPath();
    private static readonly StreamWriter LogWriter = OpenLog();

    public static event Action<string>? LineReady
    {
        add
        {
            string[] replay;
            lock (Gate)
            {
                _lineReady += value;
                replay = Backlog.ToArray();
                Backlog.Clear();
            }

            if (value is null)
            {
                return;
            }

            foreach (var line in replay)
            {
                value(line);
            }
        }

        remove
        {
            lock (Gate)
            {
                _lineReady -= value;
            }
        }
    }

    public static int Attempt => _attempt;

    public static long ElapsedMs => _clock.ElapsedMilliseconds;

    public static string LogFilePath => LogPath;

    public static void BeginAttempt(int attempt)
    {
        _attempt = attempt;
        _clock = Stopwatch.StartNew();
        TraceStartup(() => $"attempt clock started attempt={attempt}");
    }

    public static void Event(string source, string message, Exception? exception = null)
    {
        var line = Format(source, message);
        if (exception is not null)
        {
            line += Environment.NewLine + exception;
        }

        WriteHost(line);
    }

    public static void Win32(string source, string api, bool ok, int error, string extra = "")
    {
        var suffix = string.IsNullOrEmpty(extra) ? "" : " " + extra;
        Event(source, $"{api} ok={ok} lastError={error}{suffix}");
    }

    public static void AcceptKotlinLine(string line)
    {
        if (string.IsNullOrEmpty(line))
        {
            return;
        }

        // Protocol lines stay on stderr for the handshake. This copy is only the diagnostic echo.
        if (StartupTraceLevel <= 0 && IsProtocolEcho(line))
        {
            return;
        }

        WriteShared(Redact(line), outputDebugString: true);
    }

    private static void WriteHost(string line)
    {
        WriteShared(line, outputDebugString: true);
    }

    private static void WriteShared(string line, bool outputDebugString)
    {
        Action<string>? ready;
        var logFailed = false;
        var overflow = false;
        lock (Gate)
        {
            try
            {
                LogWriter.WriteLine(line);
                LogWriter.Flush();
            }
            catch (IOException)
            {
                logFailed = true;
            }

            ready = _lineReady;
            if (ready is null)
            {
                if (Backlog.Count == 400)
                {
                    Backlog.RemoveAt(0);
                    overflow = true;
                }

                Backlog.Add(line);
            }
        }

        if (outputDebugString)
        {
            DeliverToDebugger(line);
        }

        ready?.Invoke(line);

        if (overflow)
        {
            const string notice = "diagnostics backlog overflow dropped=1";
            DeliverToDebugger(notice);
            ready?.Invoke(notice);
        }

        if (logFailed)
        {
            const string notice = "diagnostics session log write failed";
            DeliverToDebugger(notice);
            ready?.Invoke(notice);
        }
    }

    /// <summary>
    /// Queues <paramref name="line"/> for the debugger thread.
    /// </summary>
    /// <param name="line">The same text written to the session log, without a trailing newline.</param>
    /// <remarks>
    /// Returns immediately. A full queue drops this debugger copy, keeps the session
    /// log line already written, and records an explicit skip notice in that log on
    /// the first drop and every 64 drops after that. The notice is not written through
    /// this method, so a full queue cannot recurse.
    /// </remarks>
    private static void DeliverToDebugger(string line)
    {
        if (_debuggerClosed != 0)
        {
            return;
        }

        if (DebuggerQueue.TryAdd(line))
        {
            return;
        }

        var dropped = Interlocked.Increment(ref _debuggerDropped);
        if (dropped == 1 || dropped % 64 == 0)
        {
            WriteFileOnly(
                "diagnostics debugger skipped pending lines dropped=" + dropped
                + "; the session log kept them");
        }
    }

    /// <summary>
    /// Stops the debugger queue and waits up to one second for lines already queued.
    /// </summary>
    /// <remarks>
    /// Called when the host window finishes closing. Lines still unsent after that
    /// second are abandoned for the debugger only. The session log already has them,
    /// and one final log line records how many were left. A second call does nothing.
    /// </remarks>
    internal static void ReleaseDebugger()
    {
        if (Interlocked.Exchange(ref _debuggerClosed, 1) != 0)
        {
            return;
        }

        DebuggerQueue.CompleteAdding();
        DebuggerThread.Join(TimeSpan.FromSeconds(1));
        var left = DebuggerQueue.Count;
        if (left > 0)
        {
            WriteFileOnly(
                "diagnostics debugger shutdown left " + left
                + " lines unsent; the session log kept them");
        }
    }

    /// <summary>Writes <paramref name="line"/> to the debugger sink that will display it.</summary>
    /// <remarks>
    /// <see cref="Debugger.IsLogging"/> is true while Visual Studio's managed debugger
    /// is accepting program output. <see cref="Debugger.Log"/> is what that window shows.
    /// <c>OutputDebugStringW</c> is used only when no managed logger is listening, so a
    /// mixed debugger does not print the line twice. A newline is added here and is not
    /// part of the logged or pane text. Exceptions are ignored so a debugger failure
    /// cannot drop the session log or the pane. This runs on the debugger thread.
    /// </remarks>
    private static void WriteToDebugger(string line)
    {
        try
        {
            var text = line + "\r\n";
            if (Debugger.IsLogging())
            {
                Debugger.Log(0, null, text);
                return;
            }

            OutputDebugString(text);
        }
        catch (Exception)
        {
        }
    }

    private static Thread StartDebuggerThread()
    {
        var thread = new Thread(RunDebugger)
        {
            IsBackground = true,
            Name = "syf-diagnostics-debugger",
        };
        thread.Start();
        return thread;
    }

    private static void RunDebugger()
    {
        foreach (var line in DebuggerQueue.GetConsumingEnumerable())
        {
            WriteToDebugger(line);
        }
    }

    private static void WriteFileOnly(string line)
    {
        lock (Gate)
        {
            try
            {
                LogWriter.WriteLine(line);
            }
            catch (IOException)
            {
            }
        }
    }

    private static bool IsProtocolEcho(string line)
    {
        return line.Contains("applet-desktop: listening", StringComparison.Ordinal)
            || line.StartsWith("applet-desktop: progress stage=", StringComparison.Ordinal);
    }

    private static string Redact(string line)
    {
        return System.Text.RegularExpressions.Regex.Replace(
            line,
            "https?://\\S+",
            "[url]",
            System.Text.RegularExpressions.RegexOptions.IgnoreCase);
    }

    private static string Format(string source, string message)
    {
        return string.Format(
            System.Globalization.CultureInfo.InvariantCulture,
            "{0:yyyy-MM-dd HH:mm:ss.fff} {1} pid={2} tid={3} session={4} attempt={5} elapsedMs={6} {7}",
            DateTime.Now,
            source,
            Environment.ProcessId,
            Environment.CurrentManagedThreadId,
            SessionId,
            _attempt,
            _clock.ElapsedMilliseconds,
            message);
    }

    private static string CreateLogPath()
    {
        var directory = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "ScreamingYellowFish",
            "SYF-Media",
            "logs");
        Directory.CreateDirectory(directory);
        return Path.Combine(directory, $"desktop-session-{SessionId}.log");
    }

    private static StreamWriter OpenLog()
    {
        var writer = new StreamWriter(new FileStream(LogPath, FileMode.Append, FileAccess.Write, FileShare.ReadWrite), Utf8)
        {
            AutoFlush = true,
        };
        if (StartupTraceLevel > 0)
        {
            var opened = Format("host", "session log " + LogPath);
            writer.WriteLine(opened);
            writer.Flush();
            DeliverToDebugger(opened);
        }

        return writer;
    }

    [DllImport("kernel32.dll", EntryPoint = "OutputDebugStringW", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern void OutputDebugString(string lpOutputString);
}

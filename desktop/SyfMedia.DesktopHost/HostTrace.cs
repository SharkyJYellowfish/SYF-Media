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
/// not display <c>OutputDebugStringW</c>. <see cref="DeliverToDebugger"/> follows
/// <see cref="DefaultTraceListener"/>: <see cref="Debugger.Log"/> when a managed
/// logger is listening, and <c>OutputDebugStringW</c> otherwise. One line is sent
/// to one of those sinks, in Debug and Release. The call does not wait on the
/// diagnostics pane.
/// </remarks>
internal static class HostTrace
{
    public static readonly string SessionId = Guid.NewGuid().ToString("N")[..8];

    private static readonly object Gate = new();
    private static readonly Encoding Utf8 = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);
    private static readonly List<string> Backlog = new();
    private static Stopwatch _clock = Stopwatch.StartNew();
    private static int _attempt;
    private static Action<string>? _lineReady;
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
        Event("host", $"attempt clock started attempt={attempt}");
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
    /// Sends <paramref name="line"/> to the debugger sink that will display it.
    /// </summary>
    /// <param name="line">The same text written to the session log, without a trailing newline.</param>
    /// <remarks>
    /// <see cref="Debugger.IsLogging"/> is true while Visual Studio's managed debugger
    /// is accepting program output. <see cref="Debugger.Log"/> is what that window shows.
    /// <c>OutputDebugStringW</c> is used only when no managed logger is listening, so a
    /// mixed debugger does not print the line twice. A newline is added here and is not
    /// part of the logged or pane text. Exceptions are ignored so a debugger failure
    /// cannot drop the session log or the pane.
    /// </remarks>
    private static void DeliverToDebugger(string line)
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
        var opened = Format("host", "session log " + LogPath);
        writer.WriteLine(opened);
        writer.Flush();
        DeliverToDebugger(opened);
        return writer;
    }

    [DllImport("kernel32.dll", EntryPoint = "OutputDebugStringW", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern void OutputDebugString(string lpOutputString);
}

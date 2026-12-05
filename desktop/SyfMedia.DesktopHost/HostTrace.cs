using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Host tracing entry point. Each event is written to Engine Diagnostics, a
/// session log under local AppData, and OutputDebugStringW. Kotlin stderr is
/// the applet's only sink; this host forwards those lines to the same three
/// destinations so Visual Studio sees them while debugging this process.
/// </summary>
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

        ready?.Invoke(line);
        if (outputDebugString)
        {
            OutputDebugString(line);
        }

        if (overflow)
        {
            const string notice = "diagnostics backlog overflow dropped=1";
            ready?.Invoke(notice);
            OutputDebugString(notice);
        }

        if (logFailed)
        {
            const string notice = "diagnostics session log write failed";
            ready?.Invoke(notice);
            OutputDebugString(notice);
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
        writer.WriteLine(Format("host", "session log " + LogPath));
        writer.Flush();
        return writer;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    private static extern void OutputDebugString(string lpOutputString);
}

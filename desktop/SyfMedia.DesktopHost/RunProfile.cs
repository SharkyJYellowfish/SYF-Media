using System.Diagnostics;
using System.Threading;
using System.Globalization;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Threading;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Opt-in host measurement. SYF_PROFILE=1 starts it. Summaries go to a JSON Lines
/// file beside the session log and are not written to the diagnostics pane.
/// Scheduling delay is how long a normal-priority dispatcher callback waited.
/// It is not input-to-paint latency or a frame rate.
/// </summary>
internal static class RunProfile
{
    /// <summary>Inclusive histogram edges, in milliseconds. The last edge is the overflow bucket.</summary>
    internal static readonly long[] BucketMs =
    {
        1, 2, 5, 10, 20, 50, 100, 250, 500, 1_000, 2_000, 5_000, 10_000, 30_000, int.MaxValue,
    };

    private static readonly bool Requested = ProfileRequested(Environment.GetEnvironmentVariable("SYF_PROFILE"));
    private static ProfileRuntime? _runtime;

    /// <summary>True when this process was started with SYF_PROFILE=1 or true.</summary>
    internal static bool Enabled => Requested;

    /// <summary>Sanitized SYF_PROFILE_LABEL, or "run".</summary>
    internal static string Label { get; } = SanitizeLabel(Environment.GetEnvironmentVariable("SYF_PROFILE_LABEL"));

    /// <summary>True when [value] is 1 or true.</summary>
    internal static bool ProfileRequested(string? value)
    {
        return value == "1" || string.Equals(value, "true", StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>Starts probes when <see cref="Enabled"/>. A second call does nothing.</summary>
    internal static void Start()
    {
        if (!Enabled || _runtime != null)
        {
            return;
        }

        var directory = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "ScreamingYellowFish",
            "SYF-Media",
            "logs");
        var runtime = new ProfileRuntime(
            true,
            Label,
            HostTrace.SessionId,
            directory,
            Dispatcher.CurrentDispatcher,
            debuggerDropped: () => HostTrace.DebuggerDropped);
        _runtime = runtime;
        runtime.Start();
        HostTrace.Event(
            "host",
            "profile output host=" + runtime.HostPath + " applet=" + runtime.AppletPath);
    }

    /// <summary>Writes a final summary and waits up to one second. Further calls do nothing.</summary>
    internal static void Stop()
    {
        _runtime?.Stop();
    }

    /// <summary>Samples [process] as the applet. Null clears it.</summary>
    internal static void AttachChild(Process? process)
    {
        _runtime?.AttachChild(process);
    }

    /// <summary>Copies SYF_PROFILE onto the applet and returns JVM system properties for it.</summary>
    internal static void ApplyTo(System.Diagnostics.ProcessStartInfo start)
    {
        if (!Enabled)
        {
            return;
        }

        start.Environment["SYF_PROFILE"] = "1";
        start.Environment["SYF_PROFILE_LABEL"] = Label;
        start.ArgumentList.Add("-Dsyf.profile=true");
        start.ArgumentList.Add("-Dsyf.profile.label=" + Label);
    }

    /// <summary>One accepted diagnostics line and the pending count after the cap.</summary>
    internal static void NoteAccepted(int pending)
    {
        _runtime?.Diagnostics.Accepted(pending);
    }

    /// <summary>
    /// One pane drain. [visible] selects the visible statistics.
    /// [elapsedMs] is the drain clock. [retained] is the collection size after the drain.
    /// </summary>
    internal static void NoteDrain(bool visible, int applied, long elapsedMs, int pending, int retained, int omitted)
    {
        _runtime?.Diagnostics.Drain(visible, applied, elapsedMs, pending, retained, omitted);
    }

    internal static string SanitizeLabel(string? raw)
    {
        if (string.IsNullOrEmpty(raw))
        {
            return "run";
        }

        var buffer = new StringBuilder(Math.Min(raw.Length, 40));
        foreach (var ch in raw)
        {
            if (buffer.Length == 40)
            {
                break;
            }

            if (char.IsLetterOrDigit(ch) || ch is '.' or '_' or '-')
            {
                buffer.Append(ch);
            }
        }

        return buffer.Length == 0 ? "run" : buffer.ToString();
    }
}

/// <summary>Delay histogram with the same edges as <see cref="RunProfile.BucketMs"/>.</summary>
internal sealed class DelayHistogram
{
    private readonly object _gate = new();
    private readonly long[] _counts = new long[RunProfile.BucketMs.Length];
    private long _total;
    private long _max;
    private long _over50;
    private long _over100;
    private long _over250;

    internal long Total
    {
        get { lock (_gate) return _total; }
    }

    internal void Add(long delayMs)
    {
        var delay = delayMs < 0 ? 0 : delayMs;
        lock (_gate)
        {
            var index = _counts.Length - 1;
            for (var i = 0; i < RunProfile.BucketMs.Length; i++)
            {
                if (delay <= RunProfile.BucketMs[i])
                {
                    index = i;
                    break;
                }
            }

            _counts[index]++;
            _total++;
            if (delay > _max)
            {
                _max = delay;
            }

            if (delay >= 50) _over50++;
            if (delay >= 100) _over100++;
            if (delay >= 250) _over250++;
        }
    }

    /// <summary>Upper edge at rank ceil(quantile * count), or null when empty.</summary>
    internal long? Percentile(double quantile)
    {
        lock (_gate)
        {
            if (_total <= 0)
            {
                return null;
            }

            var target = (long)Math.Ceiling(quantile * _total);
            if (target < 1)
            {
                target = 1;
            }

            long cumulative = 0;
            for (var i = 0; i < _counts.Length; i++)
            {
                cumulative += _counts[i];
                if (cumulative >= target)
                {
                    return RunProfile.BucketMs[i];
                }
            }

            return RunProfile.BucketMs[^1];
        }
    }

    internal long[] CopyCounts()
    {
        lock (_gate)
        {
            var copy = new long[_counts.Length];
            Array.Copy(_counts, copy, _counts.Length);
            return copy;
        }
    }

    internal string ToJson()
    {
        long total;
        long max;
        long over50;
        long over100;
        long over250;
        long[] counts;
        lock (_gate)
        {
            total = _total;
            max = _max;
            over50 = _over50;
            over100 = _over100;
            over250 = _over250;
            counts = (long[])_counts.Clone();
        }

        var p50 = PercentileText(total, counts, 0.50);
        var p95 = PercentileText(total, counts, 0.95);
        var p99 = PercentileText(total, counts, 0.99);
        return "{\"count\":" + total + ",\"max\":" + max
            + ",\"over50\":" + over50 + ",\"over100\":" + over100 + ",\"over250\":" + over250
            + ",\"p50\":" + p50 + ",\"p95\":" + p95 + ",\"p99\":" + p99
            + ",\"buckets\":[" + string.Join(',', counts) + "]}";
    }

    private static string PercentileText(long total, long[] counts, double quantile)
    {
        if (total <= 0)
        {
            return "null";
        }

        var target = (long)Math.Ceiling(quantile * total);
        if (target < 1)
        {
            target = 1;
        }

        long cumulative = 0;
        for (var i = 0; i < counts.Length; i++)
        {
            cumulative += counts[i];
            if (cumulative >= target)
            {
                return RunProfile.BucketMs[i].ToString(CultureInfo.InvariantCulture);
            }
        }

        return RunProfile.BucketMs[^1].ToString(CultureInfo.InvariantCulture);
    }
}

/// <summary>At most one outstanding UI probe.</summary>
internal sealed class ProbeGate
{
    private long _startedTicks;

    internal bool TryAcquire(long nowTicks)
    {
        return Interlocked.CompareExchange(ref _startedTicks, nowTicks, 0) == 0;
    }

    internal long? Complete(long nowTicks)
    {
        var start = Interlocked.Exchange(ref _startedTicks, 0);
        if (start == 0)
        {
            return null;
        }

        return TicksToMs(nowTicks - start);
    }

    internal long? AgeMs(long nowTicks)
    {
        var start = Interlocked.Read(ref _startedTicks);
        if (start == 0)
        {
            return null;
        }

        return TicksToMs(nowTicks - start);
    }

    private static long TicksToMs(long ticks)
    {
        return (long)(ticks * 1000.0 / Stopwatch.Frequency);
    }
}

/// <summary>Pane counters split by visibility. Profiling summaries are not accepted here.</summary>
internal sealed class DiagnosticCounters
{
    private readonly object _gate = new();
    private long _accepted;
    private int _pendingHigh;
    private long _drainsVisible;
    private long _drainsHidden;
    private long _appliedVisible;
    private long _appliedHidden;
    private long _drainMaxVisible;
    private long _drainMaxHidden;
    private readonly DelayHistogram _visible = new();
    private readonly DelayHistogram _hidden = new();
    private int _retained;
    private int _retainedPeak;
    private int _omitted;

    internal void Accepted(int pending)
    {
        lock (_gate)
        {
            _accepted++;
            if (pending > _pendingHigh)
            {
                _pendingHigh = pending;
            }
        }
    }

    internal void Drain(bool visible, int applied, long elapsedMs, int pending, int retained, int omitted)
    {
        lock (_gate)
        {
            if (visible)
            {
                _drainsVisible++;
                _appliedVisible += applied;
                if (elapsedMs > _drainMaxVisible)
                {
                    _drainMaxVisible = elapsedMs;
                }
            }
            else
            {
                _drainsHidden++;
                _appliedHidden += applied;
                if (elapsedMs > _drainMaxHidden)
                {
                    _drainMaxHidden = elapsedMs;
                }
            }

            if (pending > _pendingHigh)
            {
                _pendingHigh = pending;
            }

            _retained = retained;
            if (retained > _retainedPeak)
            {
                _retainedPeak = retained;
            }

            _omitted = omitted;
        }

        if (visible)
        {
            _visible.Add(elapsedMs);
        }
        else
        {
            _hidden.Add(elapsedMs);
        }
    }

    internal string ToJson(int debuggerDropped)
    {
        lock (_gate)
        {
            return "{\"accepted\":" + _accepted
                + ",\"pendingHigh\":" + _pendingHigh
                + ",\"drainsVisible\":" + _drainsVisible
                + ",\"drainsHidden\":" + _drainsHidden
                + ",\"appliedVisible\":" + _appliedVisible
                + ",\"appliedHidden\":" + _appliedHidden
                + ",\"drainMaxVisibleMs\":" + _drainMaxVisible
                + ",\"drainMaxHiddenMs\":" + _drainMaxHidden
                + ",\"retained\":" + _retained
                + ",\"retainedPeak\":" + _retainedPeak
                + ",\"paneOmitted\":" + _omitted
                + ",\"debuggerOmitted\":" + debuggerDropped
                + ",\"visibleDrain\":" + _visible.ToJson()
                + ",\"hiddenDrain\":" + _hidden.ToJson() + "}";
        }
    }
}

/// <summary>
/// Appends profile lines. At most one unpublished line is kept.
/// A replacement increments <see cref="Dropped"/>.
/// </summary>
internal sealed class ProfileLog
{
    private readonly object _gate = new();
    private readonly string _path;
    private readonly ManualResetEventSlim? _hold;
    private readonly ManualResetEventSlim _parked = new(false);
    private readonly Thread _thread;
    private string? _pending;
    private bool _running = true;
    private bool _busy;
    private int _dropped;

    internal ManualResetEventSlim Parked => _parked;

    internal ProfileLog(string path, ManualResetEventSlim? hold = null)
    {
        _path = path;
        _hold = hold;
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        _thread = new Thread(Drain) { IsBackground = true, Name = "syf-profile-log" };
        _thread.Start();
    }

    internal int Dropped
    {
        get { lock (_gate) return _dropped; }
    }

    internal void Publish(string line)
    {
        lock (_gate)
        {
            if (!_running)
            {
                return;
            }

            if (_pending != null)
            {
                _dropped++;
            }

            _pending = line;
            if (!_busy)
            {
                _busy = true;
                Monitor.Pulse(_gate);
            }
        }
    }

    /// <summary>Stops after the queued line. Waits at most [waitMs].</summary>
    internal bool Stop(int waitMs)
    {
        lock (_gate)
        {
            _running = false;
            Monitor.Pulse(_gate);
        }

        return _thread.Join(waitMs);
    }

    private void Drain()
    {
        if (_hold != null)
        {
            _parked.Set();
            _hold.Wait();
        }

        while (true)
        {
            string? line;
            lock (_gate)
            {
                while (_pending == null && _running)
                {
                    Monitor.Wait(_gate);
                }

                line = _pending;
                _pending = null;
                if (line == null)
                {
                    _busy = false;
                    return;
                }
            }

            try
            {
                File.AppendAllText(_path, line + Environment.NewLine, Encoding.UTF8);
            }
            catch (Exception)
            {
            }

            lock (_gate)
            {
                if (_pending == null)
                {
                    _busy = false;
                    if (!_running)
                    {
                        return;
                    }
                }
            }
        }
    }
}

/// <summary>One host profiling run. Tests construct this with a manual clock and poster.</summary>
internal sealed class ProfileRuntime
{
    private readonly bool _enabled;
    private readonly string _label;
    private readonly string _session;
    private readonly Dispatcher? _dispatcher;
    private readonly Action<Action>? _post;
    private readonly Func<long>? _ticks;
    private readonly Func<int> _debuggerDropped;
    private readonly DelayHistogram _dispatcherDelay = new();
    private readonly ProbeGate _probe = new();
    private readonly DiagnosticCounters _diagnostics = new();
    private readonly ProcessSampler _host = new();
    private readonly ProcessSampler _child = new();
    private Process? _childProcess;
    private ProfileLog? _log;
    private Timer? _timer;
    private int _ticksSeen;
    private int _busy;
    private int _stopped;
    private long _startedStamp = Stopwatch.GetTimestamp();

    internal ProfileRuntime(
        bool enabled,
        string label,
        string session,
        string directory,
        Dispatcher? dispatcher = null,
        Action<Action>? post = null,
        Func<long>? ticks = null,
        Func<int>? debuggerDropped = null)
    {
        _enabled = enabled;
        _label = label;
        _session = session;
        _dispatcher = dispatcher;
        _post = post;
        _ticks = ticks;
        _debuggerDropped = debuggerDropped ?? (() => 0);
        DirectoryPath = directory;
        HostPath = Path.Combine(directory, "profile-host-" + session + "-" + label + ".jsonl");
        AppletPath = Path.Combine(directory, "profile-applet-" + session + "-" + label + ".jsonl");
    }

    internal string DirectoryPath { get; }

    internal string HostPath { get; }

    internal string AppletPath { get; }

    internal DiagnosticCounters Diagnostics => _diagnostics;

    internal DelayHistogram DispatcherDelay => _dispatcherDelay;

    internal void Start()
    {
        if (!_enabled || _log != null)
        {
            return;
        }

        _log = new ProfileLog(HostPath);
        _log.Publish(MetaLine());
        if (_post != null || _ticks != null)
        {
            return;
        }

        _timer = new Timer(_ => Tick(), null, 250, 250);
    }

    internal void Stop()
    {
        if (Interlocked.Exchange(ref _stopped, 1) == 1)
        {
            return;
        }

        _timer?.Dispose();
        if (!_enabled || _log == null)
        {
            return;
        }

        Write("final");
        _log.Stop(1000);
    }

    internal void AttachChild(Process? process)
    {
        _childProcess = process;
    }

    /// <summary>One scheduler turn. Production calls this from the timer.</summary>
    internal void Tick()
    {
        if (!_enabled || Interlocked.Exchange(ref _busy, 1) == 1)
        {
            return;
        }

        try
        {
            _ticksSeen++;
            PostProbe();
            if (_ticksSeen % 4 == 0)
            {
                SampleProcesses();
            }

            if (_ticksSeen % 20 == 0)
            {
                Write("sample");
            }
        }
        catch (Exception)
        {
        }
        finally
        {
            Interlocked.Exchange(ref _busy, 0);
        }
    }

    internal void PostProbe()
    {
        if (!_enabled)
        {
            return;
        }

        var now = _ticks?.Invoke() ?? Stopwatch.GetTimestamp();
        if (_probe.AgeMs(now) != null)
        {
            return;
        }

        if (!_probe.TryAcquire(now))
        {
            return;
        }

        void Complete()
        {
            var delay = _probe.Complete(_ticks?.Invoke() ?? Stopwatch.GetTimestamp());
            if (delay != null)
            {
                _dispatcherDelay.Add(delay.Value);
            }
        }

        try
        {
            if (_post != null)
            {
                _post(Complete);
                return;
            }

            var dispatcher = _dispatcher;
            if (dispatcher == null)
            {
                _probe.Complete(now);
                return;
            }

            dispatcher.BeginInvoke(DispatcherPriority.Normal, Complete);
        }
        catch (Exception)
        {
            _probe.Complete(_ticks?.Invoke() ?? Stopwatch.GetTimestamp());
        }
    }

    internal void Write(string kind)
    {
        if (_log == null)
        {
            return;
        }

        var elapsed = (long)((Stopwatch.GetTimestamp() - _startedStamp) * 1000.0 / Stopwatch.Frequency);
        var outstanding = _probe.AgeMs(_ticks?.Invoke() ?? Stopwatch.GetTimestamp());
        var line = "{\"kind\":\"" + kind + "\",\"utc\":\"" + DateTime.UtcNow.ToString("o", CultureInfo.InvariantCulture)
            + "\",\"elapsedMs\":" + elapsed
            + ",\"dispatcher\":" + _dispatcherDelay.ToJson()
            + ",\"dispatcherOutstandingMs\":" + (outstanding?.ToString(CultureInfo.InvariantCulture) ?? "null")
            + ",\"diagnostics\":" + _diagnostics.ToJson(_debuggerDropped())
            + ",\"process\":{" + _host.LastJson + "}"
            + ",\"appletProcess\":{" + _child.LastJson + "}}";
        _log.Publish(line);
    }

    private void SampleProcesses()
    {
        _host.Read(Process.GetCurrentProcess());
        var child = _childProcess;
        if (child != null)
        {
            _child.Read(child);
        }
    }

    private string MetaLine()
    {
        var config = Assembly.GetExecutingAssembly().GetCustomAttribute<AssemblyConfigurationAttribute>()?.Configuration ?? "";
        return "{\"kind\":\"meta\",\"role\":\"host\",\"utc\":\"" + DateTime.UtcNow.ToString("o", CultureInfo.InvariantCulture)
            + "\",\"label\":\"" + _label + "\",\"session\":\"" + _session
            + "\",\"pid\":" + Environment.ProcessId
            + ",\"config\":" + Json(config)
            + ",\"runtime\":" + Json(RuntimeInformation.FrameworkDescription)
            + ",\"file\":" + Json(HostPath)
            + ",\"appletFile\":" + Json(AppletPath)
            + ",\"cpuConvention\":\"100 means one logical processor\""
            + ",\"bucketsMs\":[" + string.Join(',', RunProfile.BucketMs) + "]"
            + ",\"limits\":\"Dispatcher probe is scheduling delay, not input-to-paint or frame rate. Percentiles are histogram upper edges.\"}";
    }

    private static string Json(string value)
    {
        return "\"" + value.Replace("\\", "\\\\").Replace("\"", "\\\"") + "\"";
    }
}

/// <summary>One process sample. CPU is core-equivalent: 100 means one busy logical processor.</summary>
internal sealed class ProcessSampler
{
    private bool _have;
    private TimeSpan _cpu;
    private long _wall;
    private double _peakCpu;
    private long _peakWorkingSet;
    private long _peakPrivate;
    private string _last = "\"cpuPercent\":null";

    internal string LastJson => _last;

    internal void Read(Process process)
    {
        try
        {
            if (process.HasExited)
            {
                _last = "{\"exited\":true,\"peakCpuPercent\":" + Num(_peakCpu)
                    + ",\"peakWorkingSet\":" + _peakWorkingSet
                    + ",\"peakPrivate\":" + _peakPrivate + "}";
                return;
            }

            process.Refresh();
            var cpu = process.TotalProcessorTime;
            var wall = Stopwatch.GetTimestamp();
            double pct = -1;
            if (_have)
            {
                var cpuDelta = (cpu - _cpu).TotalSeconds;
                var wallDelta = (wall - _wall) / (double)Stopwatch.Frequency;
                if (wallDelta > 0)
                {
                    pct = cpuDelta / wallDelta * 100.0;
                }
            }

            _have = true;
            _cpu = cpu;
            _wall = wall;
            var workingSet = process.WorkingSet64;
            var priv = process.PrivateMemorySize64;
            var threads = process.Threads.Count;
            if (pct > _peakCpu)
            {
                _peakCpu = pct;
            }

            if (workingSet > _peakWorkingSet)
            {
                _peakWorkingSet = workingSet;
            }

            if (priv > _peakPrivate)
            {
                _peakPrivate = priv;
            }

            _last = "{\"cpuPercent\":" + (pct < 0 ? "null" : Num(pct))
                + ",\"cpuConvention\":\"100 means one logical processor\""
                + ",\"workingSet\":" + workingSet
                + ",\"privateBytes\":" + priv
                + ",\"threads\":" + threads
                + ",\"peakCpuPercent\":" + Num(_peakCpu)
                + ",\"peakWorkingSet\":" + _peakWorkingSet
                + ",\"peakPrivate\":" + _peakPrivate + "}";
        }
        catch (Exception)
        {
            _last = "{\"unavailable\":true,\"peakCpuPercent\":" + Num(_peakCpu)
                + ",\"peakWorkingSet\":" + _peakWorkingSet
                + ",\"peakPrivate\":" + _peakPrivate + "}";
        }
    }

    private static string Num(double value)
    {
        return value.ToString("0.###", CultureInfo.InvariantCulture);
    }
}

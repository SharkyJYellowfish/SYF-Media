using System.Diagnostics;
using System.Globalization;
using System.Threading;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Host startup and each surface opening keep separate clocks. Host time
/// freezes once the handshake and native initialization are both done.
/// App time starts at the surface request and freezes when that open ends.
/// </summary>
internal sealed class AttemptProgress : IDisposable
{
    private readonly int _attempt;
    private readonly long _origin;
    private readonly Action<string> _setStatus;
    private readonly object _gate = new();
    private readonly Timer _timer;
    private long _mark;
    private long _logMark;
    private long? _hostFrozenTicks;
    private long _appOrigin;
    private long? _appFrozenTicks;
    private int _appGeneration;
    private bool _appClosed;
    private bool _protocolReady;
    private bool _nativeReady;
    private long _deadline;
    private int _rank;
    private string _stage = "";
    private string _label = "";
    private string _shown = "";
    private bool _showStage;
    private bool _showApp;
    private bool _sealed;
    private bool _disposed;

    public bool IsSealed
    {
        get
        {
            lock (_gate)
            {
                return _sealed;
            }
        }
    }

    public AttemptProgress(int attempt, Action<string> setStatus)
    {
        _attempt = attempt;
        _origin = Stopwatch.GetTimestamp();
        _mark = _origin;
        _logMark = _origin;
        _setStatus = setStatus;
        _timer = new Timer(_ => Tick(), null, Timeout.InfiniteTimeSpan, Timeout.InfiniteTimeSpan);
    }

    /// <summary>Starts a fresh app-opening clock. Idle time before this call is excluded.</summary>
    public void BeginApp(int generation)
    {
        lock (_gate)
        {
            if (_disposed || _sealed)
            {
                return;
            }

            var now = Stopwatch.GetTimestamp();
            _appGeneration = generation;
            _appOrigin = now;
            _appFrozenTicks = null;
            _appClosed = false;
            _mark = now;
            _logMark = now;
            _rank = 80;
            _stage = "opening-player";
            _label = "Opening player";
            _showStage = true;
            _showApp = true;
            _deadline = 0;
            PublishLocked(now);
            ArmTimerLocked();
        }
    }

    public void Report(
        string stage,
        long? deadline = null,
        int? exitCode = null,
        string? command = null,
        string? outcome = null,
        int? surfaceGeneration = null)
    {
        lock (_gate)
        {
            if (_disposed)
            {
                return;
            }

            if (surfaceGeneration is int generation && generation != _appGeneration)
            {
                var ignoredAt = Stopwatch.GetTimestamp();
                Log(stage, ignoredAt - _logMark, false, command, outcome, exitCode, ignoredAt);
                return;
            }

            if (surfaceGeneration is not null && _appClosed)
            {
                var ignoredAt = Stopwatch.GetTimestamp();
                Log(stage, ignoredAt - _logMark, false, command, outcome, exitCode, ignoredAt);
                return;
            }

            var now = Stopwatch.GetTimestamp();
            NoteHost(stage, now);
            if (_hostFrozenTicks is not null
                && _deadline > 0
                && _stage is not "opening-player" and not "opening-timeout" and not "player-ready" and not "outcome" and not "held")
            {
                _deadline = 0;
            }

            var stepTicks = now - _logMark;
            _logMark = now;
            var force = ForcesDisplay(stage);
            var rank = Rank(stage);
            var shown = !_sealed && (force || rank >= _rank);
            if (shown)
            {
                _mark = now;
                _rank = rank;
                _stage = stage;
                _label = Label(stage, exitCode);
                _showStage = stage is not "player-ready";
                if (deadline is long armed)
                {
                    _deadline = armed;
                }
                else if (ClearsDeadline(stage))
                {
                    _deadline = 0;
                }

                if (stage is "player-ready" or "opening-timeout")
                {
                    FreezeApp(now);
                    _showApp = true;
                }
                else if (_appOrigin != 0 && !_appClosed)
                {
                    _showApp = true;
                }

                if (Seals(stage))
                {
                    _sealed = true;
                    _deadline = 0;
                    _hostFrozenTicks ??= now - _origin;
                    FreezeApp(now);
                    _showApp = _appOrigin != 0;
                }

                PublishLocked(now);
            }

            Log(stage, stepTicks, shown, command, outcome, exitCode, now);
            ArmTimerLocked();
        }
    }

    public void ShowOutcome(string label, bool includeApp)
    {
        lock (_gate)
        {
            if (_disposed || _sealed)
            {
                return;
            }

            var now = Stopwatch.GetTimestamp();
            _deadline = 0;
            _label = label;
            _showStage = true;
            _stage = "outcome";
            if (includeApp)
            {
                FreezeApp(now);
                _showApp = _appOrigin != 0;
            }

            PublishLocked(now);
            ArmTimerLocked();
            Log("outcome", 0, true, null, label, null, now);
        }
    }

    /// <summary>Stops the app clock and publishes the cancellation status.</summary>
    public void Hold(string status)
    {
        lock (_gate)
        {
            if (_disposed || _sealed)
            {
                return;
            }

            var now = Stopwatch.GetTimestamp();
            _deadline = 0;
            FreezeApp(now);
            _appGeneration = 0;
            _label = status;
            _showStage = true;
            _showApp = false;
            _stage = "held";
            PublishLocked(now);
            ArmTimerLocked();
        }
    }

    public void Seal()
    {
        lock (_gate)
        {
            _sealed = true;
            _deadline = 0;
            ArmTimerLocked();
        }
    }

    public void Dispose()
    {
        lock (_gate)
        {
            if (_disposed)
            {
                return;
            }

            _disposed = true;
            _sealed = true;
            _deadline = 0;
        }

        _timer.Dispose();
    }

    private void Tick()
    {
        lock (_gate)
        {
            if (_disposed || _sealed || !ClockRunningLocked())
            {
                return;
            }

            if (_deadline > 0 && CeilingSeconds(_deadline - Stopwatch.GetTimestamp()) <= 0)
            {
                return;
            }

            PublishLocked(Stopwatch.GetTimestamp());
        }
    }

    private void NoteHost(string stage, long now)
    {
        if (stage == "protocol-ready")
        {
            _protocolReady = true;
        }

        if (stage == "native-ready")
        {
            _nativeReady = true;
        }

        if (_protocolReady && _nativeReady && _hostFrozenTicks is null)
        {
            _hostFrozenTicks = now - _origin;
        }
    }

    private void FreezeApp(long now)
    {
        if (_appOrigin == 0 || _appFrozenTicks is not null)
        {
            return;
        }

        _appFrozenTicks = now - _appOrigin;
        _appClosed = true;
    }

    private bool ClockRunningLocked()
    {
        if (_deadline > 0)
        {
            return true;
        }

        if (_hostFrozenTicks is null)
        {
            return true;
        }

        return _appOrigin != 0 && _appFrozenTicks is null && !_appClosed;
    }

    private void ArmTimerLocked()
    {
        if (_disposed || _sealed || !ClockRunningLocked())
        {
            _timer.Change(Timeout.InfiniteTimeSpan, Timeout.InfiniteTimeSpan);
            return;
        }

        _timer.Change(TimeSpan.Zero, TimeSpan.FromMilliseconds(200));
    }

    private void PublishLocked(long now)
    {
        var status = FormatLocked(now);
        if (status == _shown)
        {
            return;
        }

        _shown = status;
        _setStatus(status);
    }

    private string FormatLocked(long now)
    {
        var head = _label;
        if (_showStage && _deadline > 0)
        {
            var seconds = CeilingSeconds(_deadline - now);
            if (seconds > 0)
            {
                head = _label + "… " + seconds.ToString(CultureInfo.InvariantCulture) + "s";
            }
        }

        var host = "Host startup: " + FormatSeconds(HostTicks(now)) + "s";
        var text = _showStage && head.Length > 0 ? head + " | " + host : host;
        if (_showApp && _appOrigin != 0)
        {
            text += " | App startup: " + FormatSeconds(AppTicks(now)) + "s";
        }

        return text;
    }

    private long HostTicks(long now)
    {
        return _hostFrozenTicks ?? now - _origin;
    }

    private long AppTicks(long now)
    {
        return _appFrozenTicks ?? now - _appOrigin;
    }

    private void Log(
        string stage,
        long stepTicks,
        bool shown,
        string? command,
        string? outcome,
        int? exitCode,
        long now)
    {
        var failure = stage is "startup-exited" or "opening-timeout" or "outcome";
        if (!failure && HostTrace.StartupTraceLevel <= 0)
        {
            return;
        }

        var basis = ReceivedByHost(stage) ? "host-received" : "host";
        var operation = _appOrigin != 0 && stage is "opening-player" or "player-ready" or "opening-timeout" or "outcome"
            ? "app"
            : "host";
        var detail = string.Format(
            CultureInfo.InvariantCulture,
            "startup stage={0} stepMs={1} hostStartupMs={2} attemptMs={3} attempt={4} basis={5} shown={6} operation={7}",
            stage,
            Milliseconds(stepTicks),
            Milliseconds(HostTicks(now)),
            Milliseconds(now - _origin),
            _attempt,
            basis,
            shown,
            operation);
        if (operation == "app")
        {
            detail += " appStartupMs=" + Milliseconds(AppTicks(now)).ToString(CultureInfo.InvariantCulture);
        }

        if (!string.IsNullOrEmpty(command))
        {
            detail += " command=" + command;
        }

        if (!string.IsNullOrEmpty(outcome))
        {
            detail += " outcome=" + outcome;
        }

        if (stage == "startup-exited")
        {
            detail += " exitCode=" + (exitCode is int code ? code.ToString(CultureInfo.InvariantCulture) : "unavailable");
        }

        HostTrace.Event("host", detail);
    }

    private static bool ReceivedByHost(string stage)
    {
        return stage is "main-entered" or "runtime-configured" or "native-initializing" or "native-ready";
    }

    private static bool ForcesDisplay(string stage)
    {
        return stage is "opening-player" or "player-ready" or "opening-timeout"
            or "startup-timeout" or "startup-cancelled" or "startup-exited";
    }

    private static bool ClearsDeadline(string stage)
    {
        return stage is "protocol-ready" or "player-ready" or "opening-timeout"
            or "startup-timeout" or "startup-cancelled" or "startup-exited";
    }

    private static bool Seals(string stage)
    {
        return stage is "startup-timeout" or "startup-cancelled" or "startup-exited";
    }

    private static int Rank(string stage)
    {
        return stage switch
        {
            "launching-java" => 10,
            "java-started" => 20,
            "main-entered" => 30,
            "runtime-configured" => 40,
            "protocol-ready" => 50,
            "native-initializing" => 60,
            "native-ready" => 70,
            "opening-player" => 80,
            "opening-timeout" => 85,
            "player-ready" => 90,
            "startup-timeout" or "startup-cancelled" or "startup-exited" => 100,
            _ => 0,
        };
    }

    private static string Label(string stage, int? exitCode)
    {
        return stage switch
        {
            "launching-java" => "Launching Java",
            "java-started" => "Java started",
            "main-entered" => "Applet main entered",
            "runtime-configured" => "Runtime configured",
            "protocol-ready" => "Protocol ready",
            "native-initializing" => "Native initialization",
            "native-ready" => "Native libraries ready",
            "opening-player" => "Opening player",
            "player-ready" => "Player ready",
            "startup-timeout" => "Player startup timed out.",
            "startup-cancelled" => "Startup cancelled",
            "opening-timeout" => "Player opening timed out.",
            "startup-exited" => exitCode is int code
                ? "Applet exited during startup with code " + code.ToString(CultureInfo.InvariantCulture) + "."
                : "Applet exited during startup. Exit code unavailable.",
            _ => stage,
        };
    }

    private static int CeilingSeconds(long remainingTicks)
    {
        if (remainingTicks <= 0)
        {
            return 0;
        }

        return (int)Math.Ceiling(remainingTicks / (double)Stopwatch.Frequency);
    }

    private static string FormatSeconds(long ticks)
    {
        if (ticks < 0)
        {
            ticks = 0;
        }

        return (ticks / (double)Stopwatch.Frequency).ToString("0.0", CultureInfo.InvariantCulture);
    }

    private static long Milliseconds(long ticks)
    {
        if (ticks <= 0)
        {
            return 0;
        }

        return (long)(ticks * 1000d / Stopwatch.Frequency);
    }
}

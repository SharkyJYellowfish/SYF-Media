using System.Diagnostics;
using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Single owner of the Kotlin desktop process. Ping, Source screens, and the
/// Compose HWND surface all use this connection. StartAsync is serialized so
/// Application and Diagnostics cannot launch a second JVM.
/// </summary>
internal sealed class EngineConnection
{
    private static readonly TimeSpan ResponseTimeout = TimeSpan.FromSeconds(5);
    private static readonly TimeSpan EmbedTimeout = TimeSpan.FromSeconds(120);
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    private readonly SynchronizationContext _ui;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly CancellationTokenSource _cancellation = new();
    private readonly List<string> _diagnosticBacklog = new();
    private Action<string>? _diagnosticLogged;
    private EngineSession? _session;
    private AttemptProgress? _progress;
    private CancellationTokenSource? _startupWait;
    private Task? _startTask;
    private Task<bool>? _surfaceTask;
    private CancellationTokenSource? _surfaceWait;
    private int _surfaceGeneration;
    private int _nextId = 1;
    private int _nextAttempt;
    private int _generation;
    private bool _shutdown;
    private bool _requestInFlight;

    public EngineConnection()
    {
        _ui = SynchronizationContext.Current ?? new SynchronizationContext();
        HostTrace.LineReady += DeliverDiagnostic;
    }

    public event Action? Changed;

    public event Action<string>? DiagnosticLogged
    {
        add
        {
            string[] replay;
            lock (_diagnosticBacklog)
            {
                _diagnosticLogged += value;
                replay = _diagnosticBacklog.ToArray();
                _diagnosticBacklog.Clear();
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
            lock (_diagnosticBacklog)
            {
                _diagnosticLogged -= value;
            }
        }
    }

    public event Action<string>? RequestLogged;

    public event Action<string>? ResponseLogged;

    public event Action<IntPtr>? ChildReady;

    /// <summary>Raised on the UI thread when Online radio Back asks to return to Source.</summary>
    public event Action? HideRequested;

    public string Status { get; private set; } = "Stopped";

    public bool IsRunning { get; private set; }

    public bool IsActive { get; private set; }

    public bool RequestInFlight => _requestInFlight;

    public bool CanStart => !IsActive && !_shutdown;

    public bool CanStop => IsActive && !_shutdown;

    public bool CanSend => IsRunning && !_requestInFlight && !_shutdown;

    public IntPtr ChildHandle { get; private set; }

    public Task StartAsync()
    {
        if (_shutdown)
        {
            return Task.CompletedTask;
        }

        if (_startTask is { IsCompleted: false })
        {
            HostTrace.Event("host", "start joins in-flight Kotlin session");
            return _startTask;
        }

        if (IsRunning)
        {
            return Task.CompletedTask;
        }

        _startTask = StartCoreAsync();
        return _startTask;
    }

    public Task<bool> ShowSurfaceAsync(IntPtr container, string initiator)
    {
        if (_surfaceTask is { IsCompleted: false })
        {
            HostTrace.Event("host", $"surface start joins in-flight initiator={initiator}");
            return _surfaceTask;
        }

        _surfaceTask = ShowSurfaceCoreAsync(container, initiator);
        return _surfaceTask;
    }

    public async Task HideSurfaceAsync(string reason)
    {
        CancelSurfaceOpening();
        if (_surfaceTask is { IsCompleted: false })
        {
            await _surfaceTask;
        }

        HostTrace.Event("host", "hide-surface " + reason);
        if (!IsRunning)
        {
            return;
        }

        await SendAsync("hide-surface");
    }

    public async Task<ProtocolResponse?> SendAsync(string command, string? argument = null, TimeSpan? timeout = null)
    {
        var result = await SendCoreAsync(command, argument, timeout ?? ResponseTimeout, CancellationToken.None, onDeadline: null);
        return result.Response;
    }

    private async Task<CommandResult> SendCoreAsync(
        string command,
        string? argument,
        TimeSpan timeout,
        CancellationToken operationToken,
        Action<long>? onDeadline)
    {
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(_cancellation.Token, operationToken);
        try
        {
            await _sendLock.WaitAsync(linked.Token);
        }
        catch (OperationCanceledException)
        {
            return new CommandResult(null, CommandFailure.Canceled);
        }

        try
        {
            var session = _session;
            if (session is null || !IsRunning || _shutdown)
            {
                return new CommandResult(null, CommandFailure.Transport);
            }

            var id = _nextId.ToString(System.Globalization.CultureInfo.InvariantCulture);
            _nextId++;
            var line = JsonSerializer.Serialize(new ProtocolRequest
            {
                id = id,
                command = command,
                argument = argument,
            }, JsonOptions);
            Publish(RequestLogged, line);
            _requestInFlight = true;
            Notify();

            try
            {
                var raw = await session.SendAsync(line, id, timeout, linked.Token, onDeadline);
                if (command == "ping" && IsRunning && onDeadline is null)
                {
                    SetStatus("Connected");
                }

                return new CommandResult(JsonSerializer.Deserialize<ProtocolResponse>(raw), CommandFailure.None);
            }
            catch (OperationCanceledException)
            {
                return new CommandResult(null, CommandFailure.Canceled);
            }
            catch (TimeoutException ex)
            {
                HostTrace.Event("host", ex.Message);
                if (IsRunning && onDeadline is null)
                {
                    SetStatus("Connected (response timed out)");
                }

                return new CommandResult(null, CommandFailure.Timeout);
            }
            catch (Exception ex) when (ex is IOException or InvalidOperationException)
            {
                HostTrace.Event("host", "send failed", ex);
                return new CommandResult(null, CommandFailure.Transport);
            }
            finally
            {
                _requestInFlight = false;
                Notify();
            }
        }
        finally
        {
            _sendLock.Release();
        }
    }

    public async Task StopAsync()
    {
        if (_shutdown)
        {
            return;
        }

        Interlocked.Increment(ref _generation);
        _progress?.Seal();
        CancelStartupWait();
        CancelSurfaceOpening();
        var session = _session;
        _session = null;
        _startTask = null;
        _surfaceTask = null;
        ChildHandle = IntPtr.Zero;
        if (session is null)
        {
            SetActive(false, "Stopped");
            return;
        }

        SetActive(false, "Stopping…");
        await StopSessionAsync(session, "diagnostics Stop Engine");
        SetActive(false, "Stopped");
    }

    public async Task ShutdownAsync()
    {
        _shutdown = true;
        Interlocked.Increment(ref _generation);
        _progress?.Seal();
        CancelStartupWait();
        Notify();
        CancelSurfaceOpening();
        _cancellation.Cancel();
        var session = _session;
        _session = null;
        _startTask = null;
        _surfaceTask = null;
        ChildHandle = IntPtr.Zero;
        if (session is null)
        {
            return;
        }

        try
        {
            await session.StopAsync("host window closing");
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "stop on close failed", ex);
        }
        finally
        {
            session.Dispose();
        }
    }

    private async Task StartCoreAsync()
    {
        var generation = Interlocked.Increment(ref _generation);
        var attemptId = Interlocked.Increment(ref _nextAttempt);
        HostTrace.BeginAttempt(attemptId);
        var progress = new AttemptProgress(attemptId, SetStatus);
        var previousProgress = Interlocked.Exchange(ref _progress, progress);
        previousProgress?.Dispose();
        using var startup = CancellationTokenSource.CreateLinkedTokenSource(_cancellation.Token);
        var previousWait = Interlocked.Exchange(ref _startupWait, startup);
        previousWait?.Cancel();
        EngineSession? session = null;
        try
        {
            IsActive = true;
            Notify();
            var settings = LaunchSettingsLoader.Load();
            session = EngineSession.Create(settings, attemptId);
            session.ProtocolLine += line => Publish(ResponseLogged, line);
            session.ChildReady += OnChildReady;
            session.HideRequested += OnHideRequested;
            session.ExitedUnexpectedly += OnExitedUnexpectedly;
            _session = session;
            await session.StartAsync(startup.Token, (stage, deadline, exitCode) => progress.Report(stage, deadline, exitCode));
            if (_shutdown || generation != Volatile.Read(ref _generation))
            {
                await StopSessionAsync(session, "superseded by another host action");
                if (ReferenceEquals(_session, session))
                {
                    _session = null;
                }

                if (!_shutdown && generation == Volatile.Read(ref _generation))
                {
                    SetActive(false, "Stopped");
                }

                return;
            }

            IsRunning = true;
            IsActive = true;
            Notify();
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "Kotlin session startup failed", ex);
            if (ReferenceEquals(_session, session))
            {
                var reason = ex is EngineStartException failure
                    ? "startup failed: " + failure.Kind
                    : "startup failed: " + ex.Message;
                await StopSessionAsync(session, reason);
                _session = null;
            }

            if (generation == Volatile.Read(ref _generation))
            {
                _startTask = null;
            }

            if (_shutdown || generation != Volatile.Read(ref _generation))
            {
                return;
            }

            if (ex is EngineStartException classified
                && classified.Kind is StartupFailureKind.TimedOut or StartupFailureKind.Cancelled or StartupFailureKind.Exited)
            {
                Deactivate();
                return;
            }

            SetActive(false, "Startup failed");
        }
        finally
        {
            if (ReferenceEquals(_startupWait, startup))
            {
                Interlocked.CompareExchange(ref _startupWait, null, startup);
            }
        }
    }

    private async Task<bool> ShowSurfaceCoreAsync(IntPtr container, string initiator)
    {
        var generation = Interlocked.Increment(ref _surfaceGeneration);
        using var wait = CancellationTokenSource.CreateLinkedTokenSource(_cancellation.Token);
        var previous = Interlocked.Exchange(ref _surfaceWait, wait);
        previous?.Cancel();
        var progress = _progress;
        var entered = Stopwatch.GetTimestamp();
        long waitStarted = 0;
        HostTrace.Event("host", $"surface requested initiator={initiator} hwnd={container}");
        try
        {
            await StartAsync();
            if (!SurfaceCurrent(generation) || wait.IsCancellationRequested)
            {
                LogSurface(null, ElapsedMilliseconds(entered), "cancellation");
                FinishSurface(generation, RunningStatus());
                return false;
            }

            if (!IsRunning || container == IntPtr.Zero)
            {
                HostTrace.Event("host", $"surface skipped running={IsRunning} hwnd={container} status={Status}");
                FinishSurface(generation, null);
                return false;
            }

            var command = ChildHandle == IntPtr.Zero ? "embed" : "show-surface";
            var argument = command == "embed" ? container.ToInt64().ToString(System.Globalization.CultureInfo.InvariantCulture) : null;
            progress?.BeginApp(generation);
            var result = await SendCoreAsync(command, argument, EmbedTimeout, wait.Token, deadline =>
            {
                waitStarted = deadline - (long)(EmbedTimeout.TotalSeconds * Stopwatch.Frequency);
                if (SurfaceCurrent(generation))
                {
                    progress?.Report("opening-player", deadline, command: command, surfaceGeneration: generation);
                }
            });
            var elapsed = ElapsedMilliseconds(waitStarted == 0 ? entered : waitStarted);
            if (!SurfaceCurrent(generation) || result.Failure == CommandFailure.Canceled || wait.IsCancellationRequested)
            {
                LogSurface(command, elapsed, "cancellation");
                FinishSurface(generation, RunningStatus());
                return false;
            }

            if (result.Failure == CommandFailure.Timeout)
            {
                LogSurface(command, elapsed, "timeout");
                if (SurfaceCurrent(generation))
                {
                    progress?.Report("opening-timeout", command: command, outcome: "timeout", surfaceGeneration: generation);
                }

                FinishSurface(generation, progress is null ? "Player opening timed out." : null);
                return false;
            }

            if (result.Response?.success == true)
            {
                LogSurface(command, elapsed, "success");
                if (SurfaceCurrent(generation))
                {
                    progress?.Report("player-ready", command: command, outcome: "success", surfaceGeneration: generation);
                }

                FinishSurface(generation, progress is null ? "Connected" : null);
                return true;
            }

            var detail = result.Response?.message ?? Status;
            HostTrace.Event("host", $"surface failed command={command} {detail}");
            if (SurfaceCurrent(generation))
            {
                progress?.ShowOutcome("Applet embed failed", includeApp: true);
            }

            FinishSurface(generation, progress is null ? "Applet embed failed" : null);
            return false;
        }
        finally
        {
            Interlocked.CompareExchange(ref _surfaceWait, null, wait);
        }
    }

    private void CancelSurfaceOpening()
    {
        var wait = _surfaceWait;
        if (wait is null && _surfaceTask is not { IsCompleted: false })
        {
            return;
        }

        var generation = Volatile.Read(ref _surfaceGeneration);
        wait?.Cancel();
        var replacement = RunningStatus();
        if (replacement is not null)
        {
            _progress?.Hold(replacement);
        }

        FinishSurface(generation, null);
    }

    private string? RunningStatus()
    {
        return !_shutdown && IsRunning ? "Connected" : null;
    }

    private bool SurfaceCurrent(int generation)
    {
        return generation == Volatile.Read(ref _surfaceGeneration) && !_shutdown;
    }

    private void FinishSurface(int generation, string? status)
    {
        if (Interlocked.CompareExchange(ref _surfaceGeneration, generation + 1, generation) != generation)
        {
            return;
        }

        if (status is null || _shutdown)
        {
            return;
        }

        SetStatus(status);
    }

    private static void LogSurface(string? command, long elapsedMs, string outcome)
    {
        var which = command is null ? "" : $"command={command} ";
        HostTrace.Event("host", $"surface {which}outcome={outcome} elapsedMs={elapsedMs}");
    }

    private static long ElapsedMilliseconds(long started)
    {
        var elapsed = Stopwatch.GetTimestamp() - started;
        if (elapsed <= 0)
        {
            return 0;
        }

        return (long)(elapsed * 1000d / Stopwatch.Frequency);
    }

    private enum CommandFailure
    {
        None,
        Timeout,
        Canceled,
        Transport,
    }

    private readonly record struct CommandResult(ProtocolResponse? Response, CommandFailure Failure);

    private void Deactivate()
    {
        IsActive = false;
        IsRunning = false;
        ChildHandle = IntPtr.Zero;
        Notify();
    }

    private void CancelStartupWait()
    {
        var wait = _startupWait;
        if (wait is null)
        {
            return;
        }

        try
        {
            wait.Cancel();
        }
        catch (ObjectDisposedException)
        {
        }
    }

    private void DeliverDiagnostic(string line)
    {
        Action<string>? handler;
        lock (_diagnosticBacklog)
        {
            handler = _diagnosticLogged;
            if (handler is null)
            {
                if (_diagnosticBacklog.Count == 400)
                {
                    _diagnosticBacklog.RemoveAt(0);
                }

                _diagnosticBacklog.Add(line);
                return;
            }
        }

        Publish(handler, line);
    }

    private void OnHideRequested()
    {
        if (SynchronizationContext.Current == _ui)
        {
            HideRequested?.Invoke();
            return;
        }

        _ui.Post(_ => HideRequested?.Invoke(), null);
    }

    private void OnChildReady(IntPtr child)
    {
        ChildHandle = child;
        PublishChild(child);
    }

    private void OnExitedUnexpectedly(int? exitCode)
    {
        _ui.Post(_ =>
        {
            var codeText = exitCode is int code ? code.ToString(System.Globalization.CultureInfo.InvariantCulture) : "unavailable";
            HostTrace.Event("host", "Kotlin session exited unexpectedly with code " + codeText);
            var session = _session;
            _session = null;
            session?.Dispose();
            _startTask = null;
            _surfaceTask = null;
            ChildHandle = IntPtr.Zero;
            IsRunning = false;
            if (_progress?.IsSealed == true)
            {
                Deactivate();
                return;
            }

            SetActive(false, "Disconnected (exit code " + codeText + ")");
        }, null);
    }

    private async Task StopSessionAsync(EngineSession? session, string reason)
    {
        if (session is null)
        {
            return;
        }

        try
        {
            await session.StopAsync(reason);
        }
        finally
        {
            session.Dispose();
        }
    }

    private void SetActive(bool active, string status)
    {
        IsActive = active;
        if (!active)
        {
            IsRunning = false;
            ChildHandle = IntPtr.Zero;
        }

        SetStatus(status);
    }

    private void SetStatus(string status)
    {
        Status = status;
        Notify();
    }

    private void PublishChild(IntPtr child)
    {
        if (ChildReady is null)
        {
            return;
        }

        if (SynchronizationContext.Current == _ui)
        {
            ChildReady.Invoke(child);
            return;
        }

        _ui.Post(_ => ChildReady?.Invoke(child), null);
    }

    private void Publish(Action<string>? handler, string line)
    {
        if (handler is null)
        {
            return;
        }

        if (SynchronizationContext.Current == _ui)
        {
            handler(line);
            return;
        }

        _ui.Post(_ => handler(line), null);
    }

    private void Notify()
    {
        if (Changed is null)
        {
            return;
        }

        if (SynchronizationContext.Current == _ui)
        {
            Changed.Invoke();
            return;
        }

        _ui.Post(_ => Changed?.Invoke(), null);
    }
}

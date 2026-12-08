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
/// <remarks>
/// <see cref="MainViewModel"/> constructs one connection on the WPF UI thread and shares it with <see cref="ApplicationViewModel"/> and <see cref="DiagnosticsViewModel"/>.
/// The connection owns the current <see cref="EngineSession"/>, the startup and surface tasks, and the shutdown token. The session owns the process and the job.
/// Events are delivered through the <see cref="SynchronizationContext"/> captured at construction. On the UI thread that is the dispatcher context.
/// <see cref="StopAsync"/> is the diagnostics stop and leaves another start possible. <see cref="ShutdownAsync"/> is window close and is terminal.
/// Listening on stderr means the process can take protocol. The child HWND arrives later, on stdout, and is a separate step from this connection's <see cref="IsRunning"/> flag.
/// </remarks>
internal sealed class EngineConnection
{
    /// <summary>Timeout for an ordinary protocol command such as <c>screen</c>, <c>select</c>, or <c>ping</c>.</summary>
    private static readonly TimeSpan ResponseTimeout = TimeSpan.FromSeconds(5);

    /// <summary>Timeout for <c>embed</c> and <c>show-surface</c>.</summary>
    private static readonly TimeSpan EmbedTimeout = TimeSpan.FromSeconds(120);

    /// <summary>Omits null protocol fields so an optional argument is absent rather than JSON null.</summary>
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    /// <summary>Context captured at construction. Session callbacks are posted here when they arrive on another thread.</summary>
    private readonly SynchronizationContext _ui;

    /// <summary>One protocol send at a time. Released after the response, timeout, or cancellation.</summary>
    private readonly SemaphoreSlim _sendLock = new(1, 1);

    /// <summary>Cancelled by <see cref="ShutdownAsync"/>. Linked into startup and send waits.</summary>
    private readonly CancellationTokenSource _cancellation = new();

    /// <summary>Guards <see cref="_diagnosticSink"/> and the lines retained until that sink is attached.</summary>
    private readonly object _paneGate = new();

    /// <summary>
    /// Pane enqueue. Invoked on the stderr reader, outside this lock, and must return without rendering.
    /// </summary>
    private Action<string>? _diagnosticSink;

    /// <summary>Lines that arrived before <see cref="AttachDiagnosticSink"/>. Capped at <see cref="DiagnosticPane.MaxPending"/>.</summary>
    private readonly Queue<string> _earlyDiagnostics = new();

    /// <summary>Early lines dropped before the sink existed. Handed to the pane once, not logged again.</summary>
    private int _earlyOmitted;

    /// <summary>Current JVM session. Null before start, after stop, and after an unexpected exit has been published.</summary>
    private EngineSession? _session;

    /// <summary>Status clock for the current startup attempt. Replaced when a newer attempt begins.</summary>
    private AttemptProgress? _progress;

    /// <summary>Token source for the in-flight handshake. Cancelled by a newer start or by stop.</summary>
    private CancellationTokenSource? _startupWait;

    /// <summary>In-flight <see cref="StartCoreAsync"/>. A second <see cref="StartAsync"/> returns this task instead of starting another JVM.</summary>
    private Task? _startTask;

    /// <summary>In-flight <see cref="ShowSurfaceCoreAsync"/>. A second show returns this task and does not start another embed.</summary>
    private Task<bool>? _surfaceTask;

    /// <summary>Token source for the in-flight embed. Cancelled when the surface is hidden or superseded.</summary>
    private CancellationTokenSource? _surfaceWait;

    /// <summary>Generation of the current surface attempt. A late completion applies only when it still matches.</summary>
    private int _surfaceGeneration;

    /// <summary>Next protocol request id. Incremented for every send, including a send that then fails.</summary>
    private int _nextId = 1;

    /// <summary>Next attempt number passed to <see cref="EngineSession.Create"/>.</summary>
    private int _nextAttempt;

    /// <summary>Start generation. Incremented by each start, stop, and shutdown so a superseded handshake does not publish state.</summary>
    private int _generation;

    /// <summary>Set by <see cref="ShutdownAsync"/>. After this, start, stop, and send become no-ops or cancelled waits.</summary>
    private bool _shutdown;

    /// <summary>
    /// True from the moment a command line is published until that send returns or fails.
    /// </summary>
    /// <remarks>
    /// <see cref="CanSend"/> and <see cref="RequestInFlight"/> both read it. It is set on the caller of <see cref="SendCoreAsync"/>, which waits on <see cref="_sendLock"/>, so two sends do not overlap.
    /// </remarks>
    private bool _requestInFlight;

    /// <summary>
    /// Captures the current synchronization context and begins retaining diagnostics lines.
    /// </summary>
    /// <remarks>
    /// <see cref="MainViewModel"/> and <see cref="OpeningHeaderCapture"/> construct this while a dispatcher context is current, so posts reach the UI thread.
    /// If <see cref="SynchronizationContext.Current"/> is null, the fallback is a default context. Its <see cref="SynchronizationContext.Post"/> queues work on the thread pool. It does not run the callback inline. <see cref="SynchronizationContext.Send"/> is the inline method, and this class does not call it.
    /// </remarks>
    public EngineConnection()
    {
        _ui = SynchronizationContext.Current ?? new SynchronizationContext();
        HostTrace.LineReady += DeliverDiagnostic;
    }

    /// <summary>Raised on <see cref="_ui"/> after status, running, or in-flight state changes.</summary>
    public event Action? Changed;

    /// <summary>
    /// Hands the pane its enqueue method. Lines already waiting are passed through that method
    /// and are not applied to a control here.
    /// </summary>
    /// <param name="sink">Accepts one line and returns. The connection does not call it under <see cref="_paneGate"/>.</param>
    /// <remarks>
    /// A second attach replaces the sink. The session log is written before a line reaches this method.
    /// </remarks>
    internal void AttachDiagnosticSink(DiagnosticPane pane)
    {
        List<string> replay;
        int omitted;
        lock (_paneGate)
        {
            _diagnosticSink = pane.Accept;
            replay = _earlyDiagnostics.ToList();
            _earlyDiagnostics.Clear();
            omitted = _earlyOmitted;
            _earlyOmitted = 0;
        }

        pane.NoteEarlierOmissions(omitted);
        foreach (var line in replay)
        {
            pane.Accept(line);
        }
    }

    /// <summary>Stops pane delivery. Later lines stay in the session log and are not enqueued.</summary>
    internal void DetachDiagnosticSink()
    {
        lock (_paneGate)
        {
            _diagnosticSink = null;
        }
    }

    /// <summary>Protocol request lines, posted to <see cref="_ui"/> before they are written.</summary>
    public event Action<string>? RequestLogged;

    /// <summary>Protocol response lines from stdout, posted to <see cref="_ui"/>.</summary>
    public event Action<string>? ResponseLogged;

    /// <summary>Applet HWND after the session accepts a ready line. Posted to <see cref="_ui"/>.</summary>
    public event Action<IntPtr>? ChildReady;

    /// <summary>
    /// Online radio Back asked the host to hide the surface. Posted to the context captured at construction.
    /// </summary>
    /// <remarks>
    /// The publisher is the session stdout reader. <see cref="ApplicationViewModel"/> subscribes and discards the returned hide task.
    /// "UI thread" is true for the normal window because that context is the dispatcher. It is not a property of the event itself.
    /// </remarks>
    public event Action? HideRequested;

    /// <summary>User-facing status. Starts as <c>Stopped</c>. Command failures in the view model can override the displayed copy.</summary>
    public string Status { get; private set; } = "Stopped";

    /// <summary>True after the listening handshake of the current session until stop, shutdown, or an unexpected exit.</summary>
    public bool IsRunning { get; private set; }

    /// <summary>True from the start of a handshake until the session is stopped or the handshake is classified as inactive.</summary>
    public bool IsActive { get; private set; }

    /// <summary>True while one protocol command is waiting for its response.</summary>
    public bool RequestInFlight => _requestInFlight;

    /// <summary>True when a new start is allowed. False during an attempt and after shutdown.</summary>
    public bool CanStart => !IsActive && !_shutdown;

    /// <summary>True when diagnostics may stop the current attempt. False after shutdown.</summary>
    public bool CanStop => IsActive && !_shutdown;

    /// <summary>True when a command may be sent: running, idle, and not shut down.</summary>
    public bool CanSend => IsRunning && !_requestInFlight && !_shutdown;

    /// <summary>Applet HWND. Zero before the ready line and after stop or unexpected exit.</summary>
    public IntPtr ChildHandle { get; private set; }

    /// <summary>
    /// Joins an in-flight start, returns immediately when already running, or starts one JVM.
    /// </summary>
    /// <returns>The current start task, or a completed task when shut down or already running.</returns>
    /// <remarks>Does not throw startup failures to the caller. Those are recorded in <see cref="Status"/> by <see cref="StartCoreAsync"/>.</remarks>
    public Task StartAsync()
    {
        if (_shutdown)
        {
            return Task.CompletedTask;
        }

        if (_startTask is { IsCompleted: false })
        {
            // A second caller, such as Diagnostics Start during the window's own start, waits on the same JVM.
            HostTrace.TraceStartup(() => "start joins in-flight Kotlin session");
            return _startTask;
        }

        if (IsRunning)
        {
            return Task.CompletedTask;
        }

        _startTask = StartCoreAsync();
        return _startTask;
    }

    /// <summary>
    /// Embeds or shows the applet in <paramref name="container"/>, joining a surface attempt that is already running.
    /// </summary>
    /// <param name="container">Host HWND. Zero is stored by the core and produces a failed show.</param>
    /// <param name="initiator">Trace label, such as a tile click or a late container-ready event.</param>
    /// <returns>
    /// True when the protocol reports success. False on timeout, cancellation, a failed response, or a skipped show.
    /// An in-flight attempt returns its existing task; <paramref name="container"/> and <paramref name="initiator"/> are not applied to that attempt.
    /// </returns>
    public Task<bool> ShowSurfaceAsync(IntPtr container, string initiator)
    {
        if (_surfaceTask is { IsCompleted: false })
        {
            // The HWND and initiator of this call are not applied to the attempt already running.
            HostTrace.TraceStartup(() => $"surface start joins in-flight initiator={initiator}");
            return _surfaceTask;
        }

        _surfaceTask = ShowSurfaceCoreAsync(container, initiator);
        return _surfaceTask;
    }

    /// <summary>
    /// Cancels an opening surface, waits for that attempt to finish, then sends <c>hide-surface</c> when the session is running.
    /// </summary>
    /// <param name="reason">Trace text. Not included in the protocol argument.</param>
    /// <returns>The task completes after the hide command, or immediately when the session is not running.</returns>
    /// <remarks>Does not stop the JVM. A running session with a failed hide still returns after <see cref="SendAsync"/>.</remarks>
    public async Task HideSurfaceAsync(string reason)
    {
        CancelSurfaceOpening();
        if (_surfaceTask is { IsCompleted: false })
        {
            // Wait out the embed that was just cancelled so its late completion cannot overlap hide-surface.
            await _surfaceTask;
        }

        HostTrace.TraceNavigation(() => "hide-surface " + reason);
        if (!IsRunning)
        {
            return;
        }

        await SendAsync("hide-surface");
    }

    /// <summary>
    /// Sends one protocol command and returns its response, using <see cref="ResponseTimeout"/> when no timeout is given.
    /// </summary>
    /// <param name="command">Protocol command name, such as <c>screen</c>, <c>select</c>, or <c>back</c>.</param>
    /// <param name="argument">Optional command argument. Omitted from the JSON when null.</param>
    /// <param name="timeout">Response wait. Null selects <see cref="ResponseTimeout"/>.</param>
    /// <returns>The deserialized response, or null when the send was cancelled, timed out, or could not be transported.</returns>
    public async Task<ProtocolResponse?> SendAsync(string command, string? argument = null, TimeSpan? timeout = null)
    {
        var result = await SendCoreAsync(command, argument, timeout ?? ResponseTimeout, CancellationToken.None, onDeadline: null);
        return result.Response;
    }

    /// <summary>
    /// Serializes one protocol send and classifies its outcome without throwing.
    /// </summary>
    /// <param name="command">Protocol command name.</param>
    /// <param name="argument">Optional argument omitted when null.</param>
    /// <param name="timeout">How long <see cref="EngineSession.SendAsync"/> waits for the matching id.</param>
    /// <param name="operationToken">Cancellation for this operation, linked with shutdown.</param>
    /// <param name="onDeadline">
    /// Called with the stopwatch deadline before the wait. Null for ordinary commands.
    /// A non-null callback also suppresses the ping and timeout status updates so an embed clock is not reported as a ping.
    /// </param>
    /// <returns>The response and <see cref="CommandFailure.None"/>, or a null response and the failure class.</returns>
    /// <remarks>
    /// Sets <see cref="RequestInFlight"/> around the wait and notifies after both entry and exit.
    /// The request id is a decimal string from <see cref="_nextId"/>.
    /// </remarks>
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

            // Ids are process-local decimals. The session completes the send only when stdout JSON carries this same id.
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
                // Embed passes onDeadline so its clock is not reported as a ping or as an ordinary command timeout.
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

    /// <summary>
    /// Stops the current session for diagnostics. A later <see cref="StartAsync"/> may launch another JVM.
    /// </summary>
    /// <returns>The task completes after the session is stopped and the status is <c>Stopped</c>, or immediately when already shut down or no session exists.</returns>
    /// <remarks>
    /// Increments <see cref="_generation"/> so an in-flight handshake cannot publish running state afterward.
    /// Does not set <see cref="_shutdown"/>.
    /// </remarks>
    public async Task StopAsync()
    {
        if (_shutdown)
        {
            return;
        }

        // Bump first so a handshake still inside StartCoreAsync fails its generation check when it resumes.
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

    /// <summary>
    /// Cancels outstanding waits and stops the session because the host window is closing.
    /// </summary>
    /// <returns>The task completes after the session stop and dispose, or immediately when there is no session.</returns>
    /// <remarks>
    /// Sets <see cref="_shutdown"/> first. Stop failures are traced. <see cref="EngineSession.Dispose"/> still runs.
    /// Unlike <see cref="StopAsync"/>, this connection does not accept another start afterward.
    /// </remarks>
    public async Task ShutdownAsync()
    {
        try
        {
            _shutdown = true;
            // Same generation bump as StopAsync, plus the token that cancels send and startup waits.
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
        finally
        {
            // The session log is already complete. This waits up to one second for debugger copies.
            HostTrace.ReleaseDebugger();
        }
    }

    /// <summary>
    /// Loads launch settings, starts one session, and publishes running state only if this generation is still current.
    /// </summary>
    /// <returns>The task completes after the handshake or after a classified startup failure has updated status.</returns>
    /// <remarks>
    /// A timeout, cancellation, or process exit deactivates without the generic <c>Startup failed</c> text.
    /// Other exceptions set that text. A superseded generation returns without overwriting a newer attempt's status.
    /// </remarks>
    private async Task StartCoreAsync()
    {
        // Stop and shutdown also increment this counter. A start that loses the race must not publish IsRunning.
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
                // Listening succeeded, but stop or a newer start already took the connection. Do not set IsRunning.
                await StopSessionAsync(session, "superseded by another host action");
                if (ReferenceEquals(_session, session))
                {
                    _session = null;
                }

                if (!_shutdown && generation == Volatile.Read(ref _generation))
                {
                    // Unreachable from the branch above. The generation counter only increases, and shutdown is not cleared.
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

    /// <summary>
    /// Starts the session if needed, then sends <c>embed</c> or <c>show-surface</c> for one generation.
    /// </summary>
    /// <param name="container">HWND passed as the embed argument. Ignored by <c>show-surface</c>.</param>
    /// <param name="initiator">Trace label recorded when the attempt starts.</param>
    /// <returns>True only when the protocol response has <c>success</c> and this generation is still current.</returns>
    /// <remarks>
    /// <c>embed</c> is used while <see cref="ChildHandle"/> is zero; afterward the command is <c>show-surface</c> with no argument.
    /// <see cref="FinishSurface"/> advances the generation so a late completion cannot change status.
    /// </remarks>
    private async Task<bool> ShowSurfaceCoreAsync(IntPtr container, string initiator)
    {
        var generation = Interlocked.Increment(ref _surfaceGeneration);
        using var wait = CancellationTokenSource.CreateLinkedTokenSource(_cancellation.Token);
        var previous = Interlocked.Exchange(ref _surfaceWait, wait);
        previous?.Cancel();
        var progress = _progress;
        var entered = Stopwatch.GetTimestamp();
        long waitStarted = 0;
        HostTrace.TraceStartup(() => $"surface requested initiator={initiator} hwnd={container}");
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

            // The first successful surface parents the Compose window. Later shows only reveal the same child.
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

    /// <summary>
    /// Cancels the surface wait and holds a running status when the session is still up.
    /// </summary>
    /// <remarks>Returns immediately when no wait and no incomplete surface task exist. Does not send <c>hide-surface</c>.</remarks>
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

    /// <summary>
    /// Status to restore when a surface attempt ends and the session is still running.
    /// </summary>
    /// <returns><c>Connected</c> when running and not shut down; otherwise null so the caller leaves status unchanged.</returns>
    private string? RunningStatus()
    {
        return !_shutdown && IsRunning ? "Connected" : null;
    }

    /// <summary>
    /// True when this surface attempt has not been replaced and the connection is not shut down.
    /// </summary>
    /// <param name="generation">Generation captured at the start of the attempt.</param>
    /// <returns>False after <see cref="FinishSurface"/> or <see cref="ShutdownAsync"/>.</returns>
    private bool SurfaceCurrent(int generation)
    {
        return generation == Volatile.Read(ref _surfaceGeneration) && !_shutdown;
    }

    /// <summary>
    /// Advances the surface generation once and optionally publishes a status for that attempt.
    /// </summary>
    /// <param name="generation">Generation that must still be current. A mismatch means a newer attempt already finished or replaced it.</param>
    /// <param name="status">Status to publish. Null, or any value after shutdown, leaves the current status alone.</param>
    /// <remarks>
    /// <see cref="Interlocked.CompareExchange(ref int, int, int)"/> bumps the generation only when it still equals <paramref name="generation"/>.
    /// </remarks>
    private void FinishSurface(int generation, string? status)
    {
        if (Interlocked.CompareExchange(ref _surfaceGeneration, generation + 1, generation) != generation)
        {
            // A hide, a newer show, or an earlier finish already moved the generation. This completion must not set status.
            return;
        }

        if (status is null || _shutdown)
        {
            return;
        }

        SetStatus(status);
    }

    /// <summary>
    /// Writes one surface outcome line with the elapsed time.
    /// </summary>
    /// <param name="command"><c>embed</c>, <c>show-surface</c>, or null when the attempt ended before a command was chosen.</param>
    /// <param name="elapsedMs">Milliseconds from the attempt or from the send deadline origin.</param>
    /// <param name="outcome">Trace token such as <c>success</c>, <c>timeout</c>, or <c>cancellation</c>.</param>
    private static void LogSurface(string? command, long elapsedMs, string outcome)
    {
        var which = command is null ? "" : $"command={command} ";
        if (outcome == "success")
        {
            HostTrace.TraceStartup(() => $"surface {which}outcome={outcome} elapsedMs={elapsedMs}");
            return;
        }

        HostTrace.Event("host", $"surface {which}outcome={outcome} elapsedMs={elapsedMs}");
    }

    /// <summary>
    /// Converts a stopwatch start timestamp into elapsed milliseconds.
    /// </summary>
    /// <param name="started">Value previously returned by <see cref="Stopwatch.GetTimestamp"/>.</param>
    /// <returns>Zero when the clock has not moved forward. Truncated toward zero otherwise.</returns>
    private static long ElapsedMilliseconds(long started)
    {
        var elapsed = Stopwatch.GetTimestamp() - started;
        if (elapsed <= 0)
        {
            return 0;
        }

        return (long)(elapsed * 1000d / Stopwatch.Frequency);
    }

    /// <summary>Why <see cref="SendCoreAsync"/> returned no usable response.</summary>
    private enum CommandFailure
    {
        /// <summary>The response was deserialized.</summary>
        None,

        /// <summary>The session wait elapsed and the caller token was not cancelled.</summary>
        Timeout,

        /// <summary>Shutdown or the operation token cancelled the wait or the send lock.</summary>
        Canceled,

        /// <summary>The session was missing, the stream failed, or another request was already in flight.</summary>
        Transport,
    }

    /// <summary>
    /// One classified send. <paramref name="Response"/> is set only when <paramref name="Failure"/> is <see cref="CommandFailure.None"/>.
    /// </summary>
    /// <param name="Response">Deserialized protocol response, or null.</param>
    /// <param name="Failure">Classification of the send.</param>
    private readonly record struct CommandResult(ProtocolResponse? Response, CommandFailure Failure);

    /// <summary>
    /// Clears running state and the child HWND without changing <see cref="Status"/>.
    /// </summary>
    /// <remarks>Used after a classified startup failure and after an unexpected exit whose progress was already sealed.</remarks>
    private void Deactivate()
    {
        IsActive = false;
        IsRunning = false;
        ChildHandle = IntPtr.Zero;
        Notify();
    }

    /// <summary>
    /// Cancels the handshake wait. A disposed source is ignored.
    /// </summary>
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

    /// <summary>
    /// Enqueues one diagnostics line for the pane.
    /// </summary>
    /// <param name="line">Line from <see cref="HostTrace.LineReady"/>. Stored as-is.</param>
    /// <remarks>
    /// <see cref="HostTrace"/> calls this outside its log lock. The sink is invoked outside
    /// <see cref="_paneGate"/> and must only enqueue. With no sink, the newest
    /// <see cref="DiagnosticPane.MaxPending"/> lines are retained and older ones are counted
    /// as omissions. This method does not write the session log and does not call the debugger.
    /// </remarks>
    private void DeliverDiagnostic(string line)
    {
        Action<string>? sink;
        lock (_paneGate)
        {
            sink = _diagnosticSink;
            if (sink is null)
            {
                _earlyDiagnostics.Enqueue(line);
                while (_earlyDiagnostics.Count > DiagnosticPane.MaxPending)
                {
                    _earlyDiagnostics.Dequeue();
                    _earlyOmitted++;
                }

                return;
            }
        }

        sink(line);
    }

    /// <summary>
    /// Raises <see cref="HideRequested"/> on <see cref="_ui"/>.
    /// </summary>
    /// <remarks>Invokes directly when already on that context. Otherwise posts, so the session reader thread does not enter the view model.</remarks>
    private void OnHideRequested()
    {
        if (SynchronizationContext.Current == _ui)
        {
            HideRequested?.Invoke();
            return;
        }

        _ui.Post(_ => HideRequested?.Invoke(), null);
    }

    /// <summary>
    /// Stores the applet HWND and publishes it to <see cref="ChildReady"/>.
    /// </summary>
    /// <param name="child">HWND already checked by the session against the launched process id.</param>
    private void OnChildReady(IntPtr child)
    {
        // Stored on the stdout reader before the UI post. ShowSurfaceCoreAsync can see the HWND before ChildReady handlers run.
        ChildHandle = child;
        PublishChild(child);
    }

    /// <summary>
    /// Posts unexpected-exit cleanup onto <see cref="_ui"/>.
    /// </summary>
    /// <param name="exitCode">Normalized exit code, or null when the session could not read one.</param>
    /// <remarks>
    /// Disposes the session, clears the start and surface tasks, and sets a disconnected status.
    /// A sealed progress object deactivates without replacing its status.
    /// </remarks>
    private void OnExitedUnexpectedly(int? exitCode)
    {
        _ui.Post(_ =>
        {
            // The process event arrives on a thread-pool thread. Dispose and the published flags run on the captured context.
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

    /// <summary>
    /// Stops and disposes one session. Dispose runs even when stop throws.
    /// </summary>
    /// <param name="session">Session to release. Null returns immediately.</param>
    /// <param name="reason">Passed to <see cref="EngineSession.StopAsync"/>.</param>
    /// <returns>The task completes after dispose.</returns>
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

    /// <summary>
    /// Sets activity and status together. An inactive connection is also not running and has no child HWND.
    /// </summary>
    /// <param name="active">New <see cref="IsActive"/> value.</param>
    /// <param name="status">Status published through <see cref="SetStatus"/>.</param>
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

    /// <summary>
    /// Replaces <see cref="Status"/> and raises <see cref="Changed"/>.
    /// </summary>
    /// <param name="status">Replacement text. Empty is stored as given.</param>
    private void SetStatus(string status)
    {
        Status = status;
        Notify();
    }

    /// <summary>
    /// Raises <see cref="ChildReady"/> on <see cref="_ui"/>.
    /// </summary>
    /// <param name="child">HWND to pass to subscribers. The stored <see cref="ChildHandle"/> is updated by the caller first.</param>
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

    /// <summary>
    /// Invokes a line handler on <see cref="_ui"/>.
    /// </summary>
    /// <param name="handler">Subscriber list. Null returns immediately.</param>
    /// <param name="line">Request, response, or diagnostics line.</param>
    /// <remarks>A handler already running on <see cref="_ui"/> is called directly so a UI subscriber does not re-enter through <c>Post</c>.</remarks>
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

    /// <summary>
    /// Raises <see cref="Changed"/> on <see cref="_ui"/>.
    /// </summary>
    /// <remarks>Direct when already on that context. A null subscriber list returns without posting.</remarks>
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

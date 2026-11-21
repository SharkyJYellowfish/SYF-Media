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
    private static readonly TimeSpan EmbedTimeout = TimeSpan.FromSeconds(15);
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    private readonly SynchronizationContext _ui;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly CancellationTokenSource _cancellation = new();
    private EngineSession? _session;
    private Task? _startTask;
    private Task<bool>? _surfaceTask;
    private int _nextId = 1;
    private int _nextAttempt;
    private int _generation;
    private bool _shutdown;
    private bool _requestInFlight;

    public EngineConnection()
    {
        _ui = SynchronizationContext.Current ?? new SynchronizationContext();
        HostTrace.LineReady += line => Publish(DiagnosticLogged, line);
    }

    public event Action? Changed;

    public event Action<string>? DiagnosticLogged;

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
        await _sendLock.WaitAsync(_cancellation.Token);
        try
        {
            var session = _session;
            if (session is null || !IsRunning || _shutdown)
            {
                return null;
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
                var raw = await session.SendAsync(line, id, timeout ?? ResponseTimeout, _cancellation.Token);
                if (command == "ping" && IsRunning)
                {
                    SetStatus("Connected");
                }

                return JsonSerializer.Deserialize<ProtocolResponse>(raw);
            }
            catch (OperationCanceledException) when (_shutdown)
            {
                return null;
            }
            catch (TimeoutException ex)
            {
                HostTrace.Event("host", ex.Message);
                if (IsRunning)
                {
                    SetStatus("Connected (response timed out)");
                }

                return null;
            }
            catch (Exception ex) when (ex is IOException or InvalidOperationException)
            {
                HostTrace.Event("host", "send failed", ex);
                return null;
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
        Notify();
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
        EngineSession? session = null;
        try
        {
            SetActive(true, "Starting…");
            var settings = LaunchSettingsLoader.Load();
            session = EngineSession.Create(settings, attemptId);
            session.ProtocolLine += line => Publish(ResponseLogged, line);
            session.ChildReady += OnChildReady;
            session.HideRequested += OnHideRequested;
            session.ExitedUnexpectedly += OnExitedUnexpectedly;
            _session = session;
            await session.StartAsync(_cancellation.Token);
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
            SetStatus("Connected");
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "Kotlin session startup failed", ex);
            if (ReferenceEquals(_session, session))
            {
                await StopSessionAsync(session, "startup failed: " + ex.Message);
                _session = null;
            }

            if (generation == Volatile.Read(ref _generation))
            {
                _startTask = null;
            }

            if (_shutdown || generation != Volatile.Read(ref _generation))
            {
                if (!_shutdown)
                {
                    SetActive(false, "Stopped");
                }

                return;
            }

            SetActive(false, "Startup failed");
        }
    }

    private async Task<bool> ShowSurfaceCoreAsync(IntPtr container, string initiator)
    {
        HostTrace.Event("host", $"surface requested initiator={initiator} hwnd={container}");
        await StartAsync();
        if (!IsRunning || container == IntPtr.Zero)
        {
            HostTrace.Event("host", $"surface skipped running={IsRunning} hwnd={container} status={Status}");
            return false;
        }

        var command = ChildHandle == IntPtr.Zero ? "embed" : "show-surface";
        var argument = command == "embed" ? container.ToInt64().ToString(System.Globalization.CultureInfo.InvariantCulture) : null;
        var response = await SendAsync(command, argument, EmbedTimeout);
        if (response?.success == true)
        {
            HostTrace.Event("host", $"surface ready command={command} child={ChildHandle}");
            return true;
        }

        var detail = response?.message ?? Status;
        HostTrace.Event("host", $"surface failed command={command} {detail}");
        SetStatus("Applet embed failed");
        return false;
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

    private void OnExitedUnexpectedly(int exitCode)
    {
        _ui.Post(_ =>
        {
            HostTrace.Event("host", $"Kotlin session exited unexpectedly with code {exitCode}");
            var session = _session;
            _session = null;
            session?.Dispose();
            _startTask = null;
            _surfaceTask = null;
            ChildHandle = IntPtr.Zero;
            IsRunning = false;
            SetActive(false, $"Disconnected (exit code {exitCode})");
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

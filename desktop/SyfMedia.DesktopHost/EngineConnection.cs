using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace SyfMedia.DesktopHost;

internal sealed class EngineConnection
{
    private static readonly TimeSpan ResponseTimeout = TimeSpan.FromSeconds(5);
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    private readonly SynchronizationContext _ui;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly CancellationTokenSource _cancellation = new();
    private EngineSession? _session;
    private Task? _startTask;
    private int _nextId = 1;
    private int _generation;
    private bool _shutdown;
    private bool _requestInFlight;

    public EngineConnection()
    {
        _ui = SynchronizationContext.Current ?? new SynchronizationContext();
    }

    public event Action? Changed;

    public event Action<string>? DiagnosticLogged;

    public event Action<string>? RequestLogged;

    public event Action<string>? ResponseLogged;

    public string Status { get; private set; } = "Stopped";

    public bool IsRunning { get; private set; }

    public bool IsActive { get; private set; }

    public bool RequestInFlight => _requestInFlight;

    public bool CanStart => !IsActive && !_shutdown;

    public bool CanStop => IsActive && !_shutdown;

    public bool CanSend => IsRunning && !_requestInFlight && !_shutdown;

    public Task StartAsync()
    {
        if (_shutdown)
        {
            return Task.CompletedTask;
        }

        if (_startTask is { IsCompleted: false })
        {
            return _startTask;
        }

        if (IsRunning)
        {
            return Task.CompletedTask;
        }

        _startTask = StartCoreAsync();
        return _startTask;
    }

    public async Task<ProtocolResponse?> SendAsync(string command, string? argument = null)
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
                var raw = await session.SendAsync(line, id, ResponseTimeout, _cancellation.Token);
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
                Publish(DiagnosticLogged, "host: " + ex.Message);
                if (IsRunning)
                {
                    SetStatus("Connected (response timed out)");
                }

                return null;
            }
            catch (Exception ex) when (ex is IOException or InvalidOperationException)
            {
                Publish(DiagnosticLogged, "host: " + ex.Message);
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
        if (session is null)
        {
            SetActive(false, "Stopped");
            return;
        }

        SetActive(false, "Stopping…");
        await StopSessionAsync(session);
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
        if (session is null)
        {
            return;
        }

        try
        {
            await session.StopAsync();
        }
        catch (Exception ex)
        {
            Publish(DiagnosticLogged, "host: stop on close failed: " + ex.Message);
        }
        finally
        {
            session.Dispose();
        }
    }

    private async Task StartCoreAsync()
    {
        var generation = Interlocked.Increment(ref _generation);
        EngineSession? session = null;
        try
        {
            SetActive(true, "Starting…");
            var settings = LaunchSettingsLoader.Load();
            session = EngineSession.Create(settings);
            session.Diagnostic += line => Publish(DiagnosticLogged, line);
            session.ProtocolLine += line => Publish(ResponseLogged, line);
            session.ExitedUnexpectedly += OnExitedUnexpectedly;
            _session = session;
            await session.StartAsync(_cancellation.Token);
            if (_shutdown || generation != Volatile.Read(ref _generation))
            {
                await StopSessionAsync(session);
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
            if (ReferenceEquals(_session, session))
            {
                await StopSessionAsync(session);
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

            Publish(DiagnosticLogged, "host: " + ex.Message);
            SetActive(false, "Startup failed");
        }
    }

    private void OnExitedUnexpectedly(int exitCode)
    {
        _ui.Post(_ =>
        {
            Publish(DiagnosticLogged, $"host: engine exited unexpectedly with code {exitCode}");
            var session = _session;
            _session = null;
            session?.Dispose();
            _startTask = null;
            IsRunning = false;
            SetActive(false, $"Disconnected (exit code {exitCode})");
        }, null);
    }

    private async Task StopSessionAsync(EngineSession? session)
    {
        if (session is null)
        {
            return;
        }

        try
        {
            await session.StopAsync();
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
        }

        SetStatus(status);
    }

    private void SetStatus(string status)
    {
        Status = status;
        Notify();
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

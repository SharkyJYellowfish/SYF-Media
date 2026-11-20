using System.Diagnostics;
using System.IO;
using System.Text;
using System.Text.Json;

namespace SyfMedia.DesktopHost;

internal sealed class EngineSession : IDisposable
{
    private static readonly TimeSpan StartupTimeout = TimeSpan.FromSeconds(15);
    private static readonly TimeSpan StopGracePeriod = TimeSpan.FromSeconds(3);
    private static readonly Encoding Utf8 = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);

    private readonly LaunchSettings _settings;
    private readonly Process _process = new();
    private readonly ChildProcessJob? _job;
    private readonly string? _jobWarning;
    private readonly TaskCompletionSource<bool> _ready = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly object _gate = new();

    private PendingRequest? _pending;
    private Task? _stopTask;
    private bool _acceptUnexpectedExit;
    private bool _disposed;

    private EngineSession(LaunchSettings settings, ChildProcessJob? job, string? jobWarning)
    {
        _settings = settings;
        _job = job;
        _jobWarning = jobWarning;
    }

    public event Action<string>? Diagnostic;

    public event Action<string>? ProtocolLine;

    public event Action<int>? ExitedUnexpectedly;

    public static EngineSession Create(LaunchSettings settings)
    {
        var job = ChildProcessJob.TryCreate(out var jobError);
        var warning = job is null ? jobError : null;
        return new EngineSession(settings, job, warning);
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        if (_jobWarning is not null)
        {
            Diagnostic?.Invoke("host: process job was not created: " + _jobWarning);
        }

        var javaExecutable = _settings.ResolvePath(_settings.JavaExecutable);
        var libDirectory = _settings.ResolvePath(_settings.EngineLibDirectory);
        if (!File.Exists(javaExecutable))
        {
            throw new EngineStartException($"Java executable was not found: {javaExecutable}");
        }

        if (!Directory.Exists(libDirectory))
        {
            throw new EngineStartException(
                $"Engine distribution was not found: {libDirectory}. Build it with gradlew :engine-desktop:installDist.");
        }

        var jars = Directory.GetFiles(libDirectory, "*.jar").OrderBy(path => path, StringComparer.OrdinalIgnoreCase).ToArray();
        if (jars.Length == 0)
        {
            throw new EngineStartException($"Engine distribution has no jars: {libDirectory}");
        }

        if (string.IsNullOrWhiteSpace(_settings.MainClass))
        {
            throw new EngineStartException("Launch configuration is missing mainClass.");
        }

        var startInfo = new ProcessStartInfo
        {
            FileName = javaExecutable,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardInputEncoding = Utf8,
            StandardOutputEncoding = Utf8,
            StandardErrorEncoding = Utf8,
            WorkingDirectory = libDirectory,
        };
        startInfo.ArgumentList.Add("-Dfile.encoding=UTF-8");
        startInfo.ArgumentList.Add("-Dstdout.encoding=UTF-8");
        startInfo.ArgumentList.Add("-Dstderr.encoding=UTF-8");
        startInfo.ArgumentList.Add("-cp");
        startInfo.ArgumentList.Add(string.Join(';', jars));
        startInfo.ArgumentList.Add(_settings.MainClass);
        _process.StartInfo = startInfo;
        _process.EnableRaisingEvents = true;
        _process.Exited += OnProcessExited;

        Diagnostic?.Invoke($"host: starting {_settings.MainClass} with {jars.Length} jars");
        Diagnostic?.Invoke("host: java " + javaExecutable);

        try
        {
            if (!_process.Start())
            {
                throw new EngineStartException("Java did not start.");
            }
        }
        catch (Exception ex) when (ex is not EngineStartException)
        {
            throw new EngineStartException("Java failed to start: " + ex.Message, ex);
        }

        _process.StandardInput.NewLine = "\n";
        _process.StandardInput.AutoFlush = true;

        if (_job is not null)
        {
            try
            {
                _job.AddProcess(_process);
            }
            catch (Exception ex)
            {
                Diagnostic?.Invoke("host: could not assign the engine to a process job: " + ex.Message);
            }
        }

        var stdoutTask = ReadStdoutAsync();
        var stderrTask = ReadStderrAsync();
        _ = ObserveReaderAsync(stdoutTask, "stdout");
        _ = ObserveReaderAsync(stderrTask, "stderr");

        var exitTask = WaitForExitSafeAsync();
        var completed = await Task.WhenAny(_ready.Task, exitTask, Task.Delay(StartupTimeout, cancellationToken));
        if (completed == _ready.Task && _ready.Task.IsCompletedSuccessfully)
        {
            _acceptUnexpectedExit = true;
            return;
        }

        if (cancellationToken.IsCancellationRequested)
        {
            await StopAsync();
            throw new EngineStartException("Engine startup was cancelled.");
        }

        var exitCode = _process.HasExited ? _process.ExitCode : (int?)null;
        await StopAsync();
        var detail = exitCode is int code
            ? $"Engine exited during startup with code {code}."
            : "Engine did not report that it was listening.";
        throw new EngineStartException(detail);
    }

    public async Task<string> SendAsync(string line, string id, TimeSpan timeout, CancellationToken cancellationToken)
    {
        var pending = new PendingRequest(id);
        lock (_gate)
        {
            if (_pending is not null)
            {
                throw new InvalidOperationException("A request is already in flight.");
            }

            if (_process.HasExited)
            {
                throw new IOException($"Engine process has exited with code {_process.ExitCode}.");
            }

            _pending = pending;
        }

        try
        {
            await _process.StandardInput.WriteLineAsync(line.AsMemory(), cancellationToken);
        }
        catch
        {
            ClearPending(pending);
            throw;
        }

        using var timeoutSource = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeoutSource.CancelAfter(timeout);
        try
        {
            return await pending.Completion.Task.WaitAsync(timeoutSource.Token);
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            ClearPending(pending);
            throw new TimeoutException($"No response for id {id} within {timeout.TotalSeconds:0} seconds.");
        }
    }

    public Task StopAsync()
    {
        lock (_gate)
        {
            _stopTask ??= StopCoreAsync();
            return _stopTask;
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _acceptUnexpectedExit = false;
        try
        {
            if (!_process.HasExited)
            {
                _process.Kill(entireProcessTree: true);
            }
        }
        catch (Exception ex)
        {
            Diagnostic?.Invoke("host: failed to terminate the engine: " + ex.Message);
        }

        _process.Dispose();
        _job?.Dispose();
    }

    private async Task StopCoreAsync()
    {
        _acceptUnexpectedExit = false;
        FailPending(new IOException("Engine is stopping."));

        if (_process.HasExited)
        {
            return;
        }

        try
        {
            _process.StandardInput.Close();
        }
        catch (Exception ex)
        {
            Diagnostic?.Invoke("host: failed to close engine stdin: " + ex.Message);
        }

        using var grace = new CancellationTokenSource(StopGracePeriod);
        try
        {
            await _process.WaitForExitAsync(grace.Token);
            Diagnostic?.Invoke($"host: engine exited with code {_process.ExitCode}");
            return;
        }
        catch (OperationCanceledException)
        {
            Diagnostic?.Invoke("host: engine did not exit after stdin closed; terminating it");
        }

        try
        {
            if (!_process.HasExited)
            {
                _process.Kill(entireProcessTree: true);
            }
        }
        catch (Exception ex)
        {
            Diagnostic?.Invoke("host: failed to terminate the engine: " + ex.Message);
        }

        try
        {
            await _process.WaitForExitAsync();
        }
        catch (Exception ex)
        {
            Diagnostic?.Invoke("host: failed while waiting for the engine to exit: " + ex.Message);
        }
    }

    private async Task ReadStdoutAsync()
    {
        while (true)
        {
            var line = await _process.StandardOutput.ReadLineAsync().ConfigureAwait(false);
            if (line is null)
            {
                FailPending(new IOException("Engine closed stdout."));
                return;
            }

            ProtocolLine?.Invoke(line);
            CompletePendingIfMatch(line);
        }
    }

    private async Task ReadStderrAsync()
    {
        while (true)
        {
            var line = await _process.StandardError.ReadLineAsync().ConfigureAwait(false);
            if (line is null)
            {
                return;
            }

            Diagnostic?.Invoke(line);
            if (line.Contains("engine-desktop: listening", StringComparison.Ordinal))
            {
                _ready.TrySetResult(true);
            }
        }
    }

    private async Task ObserveReaderAsync(Task reader, string name)
    {
        try
        {
            await reader.ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            Diagnostic?.Invoke($"host: {name} reader stopped: {ex.Message}");
        }
    }

    private async Task WaitForExitSafeAsync()
    {
        try
        {
            await _process.WaitForExitAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            Diagnostic?.Invoke("host: wait for engine exit failed: " + ex.Message);
        }
    }

    private void OnProcessExited(object? sender, EventArgs e)
    {
        if (!_acceptUnexpectedExit)
        {
            return;
        }

        _acceptUnexpectedExit = false;
        var code = 0;
        try
        {
            code = _process.ExitCode;
        }
        catch (InvalidOperationException)
        {
        }

        FailPending(new IOException($"Engine exited with code {code}."));
        ExitedUnexpectedly?.Invoke(code);
    }

    private void CompletePendingIfMatch(string line)
    {
        PendingRequest? pending;
        lock (_gate)
        {
            pending = _pending;
        }

        if (pending is null || !string.Equals(TryReadId(line), pending.Id, StringComparison.Ordinal))
        {
            return;
        }

        lock (_gate)
        {
            if (ReferenceEquals(_pending, pending))
            {
                _pending = null;
            }
        }

        pending.Completion.TrySetResult(line);
    }

    private static string? TryReadId(string line)
    {
        try
        {
            return JsonSerializer.Deserialize<ProtocolResponse>(line)?.id;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private void ClearPending(PendingRequest pending)
    {
        lock (_gate)
        {
            if (ReferenceEquals(_pending, pending))
            {
                _pending = null;
            }
        }
    }

    private void FailPending(Exception exception)
    {
        PendingRequest? pending;
        lock (_gate)
        {
            pending = _pending;
            _pending = null;
        }

        pending?.Completion.TrySetException(exception);
    }

    private sealed class PendingRequest(string id)
    {
        public string Id { get; } = id;

        public TaskCompletionSource<string> Completion { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    }
}

internal sealed class EngineStartException : Exception
{
    public EngineStartException(string message) : base(message)
    {
    }

    public EngineStartException(string message, Exception innerException) : base(message, innerException)
    {
    }
}

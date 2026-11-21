using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Owns the single Kotlin desktop JVM: engine-core protocol plus the Compose
/// applet. Handshake for process start is stderr listening; HWND ready is a
/// stdout line. Stdout otherwise stays JSON.
/// </summary>
internal sealed class EngineSession : IDisposable
{
    private static readonly TimeSpan StartupTimeout = TimeSpan.FromSeconds(15);
    private static readonly TimeSpan StopGracePeriod = TimeSpan.FromSeconds(3);
    private static readonly Encoding Utf8 = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);
    private static readonly Regex ReadyLine = new(
        @"^applet-desktop: ready child=(?<child>-?\d+) parent=(?<parent>-?\d+) pid=(?<pid>\d+)\s*$",
        RegexOptions.CultureInvariant | RegexOptions.Compiled);

    private readonly LaunchSettings _settings;
    private readonly int _attemptId;
    private readonly Process _process = new();
    private readonly ChildProcessJob? _job;
    private readonly string? _jobWarning;
    private readonly TaskCompletionSource<bool> _listening = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly object _gate = new();

    private PendingRequest? _pending;
    private Task? _stopTask;
    private bool _acceptUnexpectedExit;
    private bool _disposed;

    private EngineSession(LaunchSettings settings, int attemptId, ChildProcessJob? job, string? jobWarning)
    {
        _settings = settings;
        _attemptId = attemptId;
        _job = job;
        _jobWarning = jobWarning;
    }

    public event Action<string>? ProtocolLine;

    public event Action<IntPtr>? ChildReady;

    /// <summary>Online radio Back asks the host to hide the surface and show Source.</summary>
    public event Action? HideRequested;

    public event Action<int>? ExitedUnexpectedly;

    public IntPtr ChildHandle { get; private set; }

    public int ProcessId { get; private set; }

    public static EngineSession Create(LaunchSettings settings, int attemptId)
    {
        var job = ChildProcessJob.TryCreate(out var jobError);
        var warning = job is null ? jobError : null;
        return new EngineSession(settings, attemptId, job, warning);
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        if (_jobWarning is not null)
        {
            HostTrace.Event("host", "process job was not created: " + _jobWarning);
        }

        var javaExecutable = _settings.ResolvePath(_settings.JavaExecutable);
        var libDirectory = _settings.ResolvePath(_settings.AppletLibDirectory);
        if (!File.Exists(javaExecutable))
        {
            throw new EngineStartException($"Java executable was not found: {javaExecutable}");
        }

        if (!Directory.Exists(libDirectory))
        {
            throw new EngineStartException(
                $"Kotlin desktop distribution was not found: {libDirectory}. Build it with gradlew :applet-desktop:installDist.");
        }

        var jars = Directory.GetFiles(libDirectory, "*.jar").OrderBy(path => path, StringComparer.OrdinalIgnoreCase).ToArray();
        if (jars.Length == 0)
        {
            throw new EngineStartException($"Kotlin desktop distribution has no jars: {libDirectory}");
        }

        if (string.IsNullOrWhiteSpace(_settings.AppletMainClass))
        {
            throw new EngineStartException("Launch configuration is missing appletMainClass.");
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
        // SYF_DIAG_JVM is diagnostic-only. A normal Visual Studio launch leaves it unset.
        // Arguments are JVM options and must precede -cp. They are not applied to owner runs.
        var diagnosticJvm = Environment.GetEnvironmentVariable("SYF_DIAG_JVM");
        if (!string.IsNullOrWhiteSpace(diagnosticJvm))
        {
            HostTrace.Event("host", "diagnostic jvm args " + diagnosticJvm);
            foreach (var arg in diagnosticJvm.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
            {
                startInfo.ArgumentList.Add(arg);
            }
        }

        startInfo.ArgumentList.Add("-Dfile.encoding=UTF-8");
        startInfo.ArgumentList.Add("-Dstdout.encoding=UTF-8");
        startInfo.ArgumentList.Add("-Dstderr.encoding=UTF-8");
        startInfo.ArgumentList.Add("-Dsun.java2d.uiScale=1");
        startInfo.ArgumentList.Add("-cp");
        startInfo.ArgumentList.Add(string.Join(';', jars));
        startInfo.ArgumentList.Add(_settings.AppletMainClass);
        startInfo.ArgumentList.Add("--session");
        startInfo.ArgumentList.Add(HostTrace.SessionId);
        startInfo.ArgumentList.Add("--attempt");
        startInfo.ArgumentList.Add(_attemptId.ToString(CultureInfo.InvariantCulture));
        _process.StartInfo = startInfo;
        _process.EnableRaisingEvents = true;
        _process.Exited += OnProcessExited;

        HostTrace.Event("host", $"starting {_settings.AppletMainClass} jars={jars.Length} java={javaExecutable}");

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

        ProcessId = _process.Id;
        _process.StandardInput.NewLine = "\n";
        _process.StandardInput.AutoFlush = true;
        HostTrace.Event("host", $"process started pid={ProcessId}");

        if (_job is not null)
        {
            try
            {
                _job.AddProcess(_process);
            }
            catch (Exception ex)
            {
                HostTrace.Event("host", "could not assign the Kotlin session to a process job", ex);
            }
        }

        _ = ObserveReaderAsync(ReadStdoutAsync(), "stdout");
        _ = ObserveReaderAsync(ReadStderrAsync(), "stderr");

        var exitTask = WaitForExitSafeAsync();
        var completed = await Task.WhenAny(_listening.Task, exitTask, Task.Delay(StartupTimeout, cancellationToken));
        if (completed == _listening.Task && _listening.Task.IsCompletedSuccessfully)
        {
            _acceptUnexpectedExit = true;
            HostTrace.Event("host", $"handshake listening accepted pid={ProcessId}");
            return;
        }

        if (cancellationToken.IsCancellationRequested)
        {
            await StopAsync("startup cancelled");
            throw new EngineStartException("Kotlin session startup was cancelled.");
        }

        var exitCode = SafeExitCode();
        var outcome = _process.HasExited
            ? $"exited before handshake code={exitCode}"
            : "handshake timeout";
        HostTrace.Event("host", outcome);
        await StopAsync(outcome);
        var detail = _process.HasExited
            ? $"Kotlin session exited during startup with code {exitCode}."
            : "Kotlin session did not report that it was listening.";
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
                throw new IOException($"Kotlin session has exited with code {SafeExitCode()}.");
            }

            _pending = pending;
        }

        try
        {
            await _process.StandardInput.WriteLineAsync(line.AsMemory(), cancellationToken);
        }
        catch (Exception ex)
        {
            ClearPending(pending);
            HostTrace.Event("host", "stdin write failed", ex);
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

    public Task StopAsync(string reason)
    {
        lock (_gate)
        {
            HostTrace.Event("host", $"stop requested reason={reason} alreadyStopping={_stopTask is not null}");
            _stopTask ??= StopCoreAsync(reason);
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
            HostTrace.Event("host", "failed to terminate the Kotlin session", ex);
        }

        _process.Dispose();
        _job?.Dispose();
    }

    private async Task StopCoreAsync(string reason)
    {
        _acceptUnexpectedExit = false;
        FailPending(new IOException("Kotlin session is stopping: " + reason));
        HostTrace.Event("host", $"stop begin reason={reason} hasExited={_process.HasExited}");
        if (_process.HasExited)
        {
            HostTrace.Event("host", $"stop already exited code={SafeExitCode()}");
            return;
        }

        try
        {
            _process.StandardInput.Close();
            HostTrace.Event("host", "stdin closed");
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "failed to close Kotlin stdin", ex);
        }

        using var grace = new CancellationTokenSource(StopGracePeriod);
        try
        {
            await _process.WaitForExitAsync(grace.Token);
            HostTrace.Event("host", $"exited after stdin close code={_process.ExitCode}");
            return;
        }
        catch (OperationCanceledException)
        {
            HostTrace.Event("host", "did not exit after stdin closed; terminating it");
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
            HostTrace.Event("host", "failed to terminate the Kotlin session", ex);
        }

        try
        {
            await _process.WaitForExitAsync();
            HostTrace.Event("host", $"terminated code={SafeExitCode()}");
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "failed while waiting for the Kotlin session to exit", ex);
        }
    }

    private async Task ReadStdoutAsync()
    {
        while (true)
        {
            var line = await _process.StandardOutput.ReadLineAsync().ConfigureAwait(false);
            if (line is null)
            {
                FailPending(new IOException("Kotlin session closed stdout."));
                return;
            }

            if (line == "applet-desktop: request-hide")
            {
                HostTrace.Event("host", "online radio Back requested hide-surface");
                HideRequested?.Invoke();
                continue;
            }

            var match = ReadyLine.Match(line);
            if (match.Success)
            {
                if (!long.TryParse(match.Groups["child"].Value, NumberStyles.Integer, CultureInfo.InvariantCulture, out var childBits))
                {
                    HostTrace.Event("host", "ready line had a bad child HWND: " + line);
                    continue;
                }

                var child = (IntPtr)childBits;
                NativeMethods.GetWindowThreadProcessId(child, out var windowPid);
                if (windowPid != (uint)_process.Id)
                {
                    HostTrace.Event("host", $"HWND {child} belongs to pid {windowPid}, not launched pid={_process.Id}");
                    continue;
                }

                ChildHandle = child;
                HostTrace.Event("host", $"handshake received child={child} parent={match.Groups["parent"].Value} pid={_process.Id}");
                ChildReady?.Invoke(child);
                continue;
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

            HostTrace.AcceptKotlinLine(line);
            if (line.Contains("applet-desktop: listening", StringComparison.Ordinal))
            {
                _listening.TrySetResult(true);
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
            HostTrace.Event("host", $"{name} reader stopped", ex);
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
            HostTrace.Event("host", "wait for Kotlin session exit failed", ex);
        }
    }

    private void OnProcessExited(object? sender, EventArgs e)
    {
        var code = SafeExitCode();
        HostTrace.Event("host", $"Exited event code={code} acceptUnexpected={_acceptUnexpectedExit}");
        if (!_acceptUnexpectedExit)
        {
            return;
        }

        _acceptUnexpectedExit = false;
        FailPending(new IOException($"Kotlin session exited with code {code}."));
        ExitedUnexpectedly?.Invoke(code);
    }

    private int SafeExitCode()
    {
        try
        {
            return _process.HasExited ? _process.ExitCode : int.MinValue;
        }
        catch (InvalidOperationException)
        {
            return int.MinValue;
        }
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

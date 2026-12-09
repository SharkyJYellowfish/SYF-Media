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
/// <remarks>
/// <see cref="EngineConnection"/> creates a session per start attempt and is the only production caller. The session owns the <see cref="Process"/>, the optional <see cref="ChildProcessJob"/>, and the single pending request.
/// Stderr <c>applet-desktop: listening</c> completes startup. Stdout <c>applet-desktop: ready</c> is later and carries the child HWND. Other stdout lines are JSON responses correlated by id.
/// Readers run on thread-pool continuations. <see cref="OnProcessExited"/> runs on a thread-pool thread. The connection posts UI work from those callbacks.
/// <see cref="StopAsync"/> closes stdin and waits. <see cref="Dispose"/> skips that wait and kills the tree.
/// </remarks>
internal sealed class EngineSession : IDisposable
{
    /// <summary>How long <see cref="StartAsync"/> waits for the stderr listening line before stopping the process.</summary>
    private static readonly TimeSpan StartupTimeout = TimeSpan.FromSeconds(120);

    /// <summary>How long <see cref="StopCoreAsync"/> waits after closing stdin before <c>Kill</c>.</summary>
    private static readonly TimeSpan StopGracePeriod = TimeSpan.FromSeconds(3);

    /// <summary>UTF-8 without a BOM for the redirected Java streams.</summary>
    private static readonly Encoding Utf8 = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);

    /// <summary>Stdout handshake that carries the applet HWND. Decimal child and parent handles and the process id.</summary>
    private static readonly Regex ReadyLine = new(
        @"^applet-desktop: ready child=(?<child>-?\d+) parent=(?<parent>-?\d+) pid=(?<pid>\d+)\s*$",
        RegexOptions.CultureInvariant | RegexOptions.Compiled);

    /// <summary>Java path, applet library directory, and main class captured at <see cref="Create"/>. Read only by <see cref="StartAsync"/>.</summary>
    private readonly LaunchSettings _settings;

    /// <summary>Host attempt number passed to the JVM as <c>--attempt</c> and included in traces.</summary>
    private readonly int _attemptId;

    /// <summary>The Java process. Created in <see cref="StartAsync"/> and disposed by <see cref="Dispose"/>.</summary>
    private readonly Process _process = new();

    /// <summary>Optional job that kills Java if the host dies. Null when the job could not be created.</summary>
    private readonly ChildProcessJob? _job;

    /// <summary>Win32 message from a failed job create. Logged once at start. Null when the job exists.</summary>
    private readonly string? _jobWarning;

    /// <summary>Completed when stderr contains <c>applet-desktop: listening</c>.</summary>
    private readonly TaskCompletionSource<bool> _listening = new(TaskCreationOptions.RunContinuationsAsynchronously);

    /// <summary>Guards <see cref="_pending"/> and <see cref="_stopTask"/>.</summary>
    private readonly object _gate = new();

    /// <summary>Startup progress callback supplied to the current <see cref="StartAsync"/>.</summary>
    private Action<string, long?, int?>? _reportStage;

    /// <summary>The single protocol request waiting for a JSON line with the same id. Null when idle.</summary>
    private PendingRequest? _pending;

    /// <summary>The in-flight <see cref="StopCoreAsync"/>. Later <see cref="StopAsync"/> calls return the same task.</summary>
    private Task? _stopTask;

    /// <summary>
    /// When true, <see cref="OnProcessExited"/> reports <see cref="ExitedUnexpectedly"/>.
    /// False during startup and after a requested stop so those exits are not reported twice.
    /// </summary>
    private bool _acceptUnexpectedExit;

    /// <summary>Set by the first <see cref="Dispose"/>. A second call returns before touching the process or the job.</summary>
    private bool _disposed;

    /// <summary>
    /// Stores launch inputs. The process is not started until <see cref="StartAsync"/>.
    /// </summary>
    /// <param name="settings">Java path, applet library directory, and main class.</param>
    /// <param name="attemptId">Host attempt counter, forwarded on the Java command line.</param>
    /// <param name="job">Job that should own the process, or null when creation failed.</param>
    /// <param name="jobWarning">Failure text for a null <paramref name="job"/>. Null when the job was created.</param>
    private EngineSession(LaunchSettings settings, int attemptId, ChildProcessJob? job, string? jobWarning)
    {
        _settings = settings;
        _attemptId = attemptId;
        _job = job;
        _jobWarning = jobWarning;
    }

    /// <summary>Raised for each stdout line that is neither the ready handshake nor <c>applet-desktop: request-hide</c>.</summary>
    public event Action<string>? ProtocolLine;

    /// <summary>Raised when a ready line's child HWND belongs to this session's process. The argument is that HWND.</summary>
    public event Action<IntPtr>? ChildReady;

    /// <summary>Online radio Back asks the host to hide the surface and show Source.</summary>
    public event Action? HideRequested;

    /// <summary>
    /// Raised once after the listening handshake when the process exits without <see cref="StopAsync"/> or <see cref="Dispose"/> having cleared acceptance.
    /// The argument is the exit code, or null when it cannot be read.
    /// </summary>
    public event Action<int?>? ExitedUnexpectedly;

    /// <summary>Applet HWND from the ready line. Zero until that line is accepted.</summary>
    public IntPtr ChildHandle { get; private set; }

    /// <summary>OS process id after <see cref="Process.Start"/> succeeds. Zero before that.</summary>
    public int ProcessId { get; private set; }

    /// <summary>
    /// Creates a session and tries to allocate its kill-on-close job.
    /// </summary>
    /// <param name="settings">Launch paths and main class. Not validated until <see cref="StartAsync"/>.</param>
    /// <param name="attemptId">Attempt number stored for the Java command line.</param>
    /// <returns>A session that has not started Java. Job creation failure is kept as a warning, not an exception.</returns>
    public static EngineSession Create(LaunchSettings settings, int attemptId)
    {
        var job = ChildProcessJob.TryCreate(out var jobError);
        var warning = job is null ? jobError : null;
        return new EngineSession(settings, attemptId, job, warning);
    }

    /// <summary>
    /// Starts Java, attaches the job when one exists, and waits until stderr reports that the protocol is listening.
    /// </summary>
    /// <param name="cancellationToken">Cancels the wait. The process is stopped and <see cref="EngineStartException"/> is thrown with <see cref="StartupFailureKind.Cancelled"/>.</param>
    /// <param name="reportStage">
    /// Optional progress sink. The string is a stage name, the long is a stopwatch deadline tick or null, and the int is an exit code or null.
    /// </param>
    /// <returns>The task completes when <c>applet-desktop: listening</c> has been seen. The HWND may arrive later on stdout.</returns>
    /// <exception cref="EngineStartException">
    /// Java or the distribution is missing, the process exits first, the wait is cancelled, or <see cref="StartupTimeout"/> elapses.
    /// </exception>
    /// <remarks>
    /// Readers for stdout and stderr are started before the wait and are not stopped on success.
    /// <see cref="_acceptUnexpectedExit"/> becomes true only after listening is accepted, so a startup exit is handled here rather than as <see cref="ExitedUnexpectedly"/>.
    /// <c>SYF_DIAG_JVM</c>, when set, is split on newlines and inserted before <c>-cp</c>. A normal launch leaves it unset.
    /// </remarks>
    public async Task StartAsync(CancellationToken cancellationToken, Action<string, long?, int?>? reportStage)
    {
        _reportStage = reportStage;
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
            HostTrace.TraceStartup(() => "diagnostic jvm args " + diagnosticJvm);
            foreach (var arg in diagnosticJvm.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
            {
                startInfo.ArgumentList.Add(arg);
            }
        }

        RunProfile.ApplyTo(startInfo);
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

        HostTrace.TraceStartup(() => $"starting {_settings.AppletMainClass} jars={jars.Length} java={javaExecutable}");
        ReportStage("launching-java", null, null);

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
        RunProfile.AttachChild(_process);
        _process.StandardInput.NewLine = "\n";
        _process.StandardInput.AutoFlush = true;
        HostTrace.TraceStartup(() => $"process started pid={ProcessId}");
        var handshakeDeadline = Stopwatch.GetTimestamp() + StopwatchTicks(StartupTimeout);
        ReportStage("java-started", handshakeDeadline, null);

        if (_job is not null)
        {
            try
            {
                // Failure leaves Java running with no kill-on-close coverage. Startup still waits for listening.
                _job.AddProcess(_process);
            }
            catch (Exception ex)
            {
                HostTrace.Event("host", "could not assign the Kotlin session to a process job", ex);
            }
        }

        // Readers outlive this method. Their exceptions are observed by ObserveReaderAsync and are not returned to the caller.
        _ = ObserveReaderAsync(ReadStdoutAsync(), "stdout");
        _ = ObserveReaderAsync(ReadStderrAsync(), "stderr");

        // Three endings: listening, process exit, or the 120 second deadline. The first one wins.
        var exitTask = WaitForExitSafeAsync();
        using var timeoutSource = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var remaining = RemainingUntil(handshakeDeadline);
        var delay = remaining <= TimeSpan.Zero
            ? Task.CompletedTask
            : Task.Delay(remaining, timeoutSource.Token);
        await Task.WhenAny(_listening.Task, exitTask, delay);
        // Cancel the delay that lost the race. ObserveDelay takes its cancellation so it is not unobserved.
        timeoutSource.Cancel();
        ObserveDelay(delay);
        if (cancellationToken.IsCancellationRequested)
        {
            ReportStage("startup-cancelled", null, null);
            await StopAsync("startup cancelled");
            throw new EngineStartException("Startup cancelled.", StartupFailureKind.Cancelled);
        }

        if (_listening.Task.IsCompletedSuccessfully)
        {
            // Later exits are unexpected. Startup exits above are reported as EngineStartException instead.
            _acceptUnexpectedExit = true;
            ReportStage("protocol-ready", null, null);
            HostTrace.TraceStartup(() => $"handshake listening accepted pid={ProcessId}");
            return;
        }

        if (TrySnapshotExit(out var exitCode))
        {
            ReportStage("startup-exited", null, exitCode);
            var codeText = exitCode is int code ? code.ToString(CultureInfo.InvariantCulture) : "unavailable";
            HostTrace.Event("host", "exited before handshake code=" + codeText);
            await StopAsync("exited before handshake");
            var detail = exitCode is int observed
                ? $"Applet exited during startup with code {observed.ToString(CultureInfo.InvariantCulture)}."
                : "Applet exited during startup. Exit code unavailable.";
            throw new EngineStartException(detail, StartupFailureKind.Exited);
        }

        ReportStage("startup-timeout", null, null);
        HostTrace.Event("host", "handshake timeout");
        await StopAsync("handshake timeout");
        throw new EngineStartException("Player startup timed out.", StartupFailureKind.TimedOut);
    }

    /// <summary>
    /// Observes a delay task that <see cref="StartAsync"/> cancelled so its exception is not left unobserved.
    /// </summary>
    /// <param name="delay">The <see cref="Task.Delay(TimeSpan, CancellationToken)"/> raced against the handshake. A successfully completed delay is ignored.</param>
    private static void ObserveDelay(Task delay)
    {
        if (delay.IsCompletedSuccessfully)
        {
            return;
        }

        _ = delay.ContinueWith(
            static task => _ = task.Exception,
            CancellationToken.None,
            TaskContinuationOptions.ExecuteSynchronously,
            TaskScheduler.Default);
    }

    /// <summary>
    /// Writes one protocol line and waits for the stdout JSON object whose id matches <paramref name="id"/>.
    /// </summary>
    /// <param name="line">Complete JSON request line. A newline is added by the writer.</param>
    /// <param name="id">Id that <see cref="CompletePendingIfMatch"/> must find in the response.</param>
    /// <param name="timeout">How long to wait after the write is issued. A non-positive remaining time cancels immediately.</param>
    /// <param name="cancellationToken">Caller cancellation. Distinct from a timeout.</param>
    /// <param name="onDeadline">Optional callback invoked before the wait, with the absolute stopwatch timestamp at which the wait expires. It is not invoked when the timer fires.</param>
    /// <returns>The matching raw stdout line.</returns>
    /// <exception cref="InvalidOperationException">Another request is already in <see cref="_pending"/>.</exception>
    /// <exception cref="IOException">The process has already exited.</exception>
    /// <exception cref="TimeoutException">The wait elapsed and <paramref name="cancellationToken"/> was not cancelled. The pending request is cleared.</exception>
    /// <exception cref="OperationCanceledException"><paramref name="cancellationToken"/> was cancelled. The pending request is cleared.</exception>
    /// <remarks>
    /// Only one request may be in flight. The write itself is not given a separate timeout.
    /// A write failure clears the pending slot and rethrows the original exception.
    /// </remarks>
    public async Task<string> SendAsync(
        string line,
        string id,
        TimeSpan timeout,
        CancellationToken cancellationToken,
        Action<long>? onDeadline = null)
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
                throw new IOException("Kotlin session has exited with code " + ExitCodeText() + ".");
            }

            _pending = pending;
        }

        try
        {
            await _process.StandardInput.WriteLineAsync(line.AsMemory(), cancellationToken);
        }
        catch (Exception ex)
        {
            // The slot must be empty before the exception leaves, or the next send is rejected as already in flight.
            ClearPending(pending);
            HostTrace.Event("host", "stdin write failed", ex);
            throw;
        }

        var deadline = Stopwatch.GetTimestamp() + StopwatchTicks(timeout);
        onDeadline?.Invoke(deadline);
        using var timeoutSource = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var remaining = RemainingUntil(deadline);
        if (remaining <= TimeSpan.Zero)
        {
            timeoutSource.Cancel();
        }
        else
        {
            timeoutSource.CancelAfter(remaining);
        }

        try
        {
            return await pending.Completion.Task.WaitAsync(timeoutSource.Token);
        }
        catch (OperationCanceledException)
        {
            ClearPending(pending);
            // WaitAsync uses one token for both the deadline and the caller. Caller cancellation wins when both are set.
            if (!cancellationToken.IsCancellationRequested)
            {
                throw new TimeoutException($"No response for id {id} within {timeout.TotalSeconds:0} seconds.");
            }

            throw;
        }
    }

    /// <summary>
    /// Converts a duration into <see cref="Stopwatch"/> ticks for a deadline stored as a timestamp.
    /// </summary>
    /// <param name="duration">Interval measured from now by the caller.</param>
    /// <returns>The duration in stopwatch ticks, truncated toward zero by the cast from seconds.</returns>
    private static long StopwatchTicks(TimeSpan duration)
    {
        return (long)(duration.TotalSeconds * Stopwatch.Frequency);
    }

    /// <summary>
    /// Time left until a stopwatch deadline, rounded up to the next millisecond and clamped for a timeout source.
    /// </summary>
    /// <param name="deadline">Absolute <see cref="Stopwatch.GetTimestamp"/> value.</param>
    /// <returns><see cref="TimeSpan.Zero"/> when the deadline has passed. Never larger than <see cref="int.MaxValue"/> milliseconds.</returns>
    private static TimeSpan RemainingUntil(long deadline)
    {
        var remaining = deadline - Stopwatch.GetTimestamp();
        if (remaining <= 0)
        {
            return TimeSpan.Zero;
        }

        var milliseconds = Math.Ceiling(remaining * 1000d / Stopwatch.Frequency);
        if (milliseconds >= int.MaxValue)
        {
            return TimeSpan.FromMilliseconds(int.MaxValue);
        }

        return TimeSpan.FromMilliseconds(milliseconds);
    }

    /// <summary>
    /// Starts one stop sequence and returns that same task to later callers.
    /// </summary>
    /// <param name="reason">Trace and pending-failure text. Not sent to the applet as a protocol command.</param>
    /// <returns>The in-flight <see cref="StopCoreAsync"/> task. Completes after a graceful exit or a forced kill.</returns>
    /// <remarks>Safe to call more than once. Does not dispose the process or the job.</remarks>
    public Task StopAsync(string reason)
    {
        lock (_gate)
        {
            HostTrace.TraceStartup(() => $"stop requested reason={reason} alreadyStopping={_stopTask is not null}");
            _stopTask ??= StopCoreAsync(reason);
            return _stopTask;
        }
    }

    /// <summary>
    /// Stops accepting an unexpected-exit report, kills the process tree if it is still running, and releases the process and job.
    /// </summary>
    /// <remarks>
    /// This is the abrupt path. It does not close stdin or wait <see cref="StopGracePeriod"/>.
    /// A second call returns immediately. Kill and dispose failures are traced and not rethrown.
    /// Closing the job handle also kills processes still assigned to it.
    /// </remarks>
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

    /// <summary>
    /// Closes stdin, waits up to <see cref="StopGracePeriod"/>, then kills the process tree if it is still running.
    /// </summary>
    /// <param name="reason">Included in the exception given to any in-flight protocol request.</param>
    /// <returns>The task completes after the process has exited or after the kill wait finishes. Exceptions from kill and wait are traced.</returns>
    /// <remarks>
    /// Clears <see cref="_acceptUnexpectedExit"/> first so the exit event does not also raise <see cref="ExitedUnexpectedly"/>.
    /// </remarks>
    private async Task StopCoreAsync(string reason)
    {
        _acceptUnexpectedExit = false;
        FailPending(new IOException("Kotlin session is stopping: " + reason));
        HostTrace.TraceStartup(() => $"stop begin reason={reason} hasExited={_process.HasExited}");
        if (_process.HasExited)
        {
            HostTrace.TraceStartup(() => "stop already exited code=" + ExitCodeText());
            return;
        }

        try
        {
            // The applet treats end of stdin as shutdown. The grace period gives that path time to exit before Kill.
            _process.StandardInput.Close();
            HostTrace.TraceStartup(() => "stdin closed");
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "failed to close Kotlin stdin", ex);
        }

        using var grace = new CancellationTokenSource(StopGracePeriod);
        try
        {
            await _process.WaitForExitAsync(grace.Token);
            HostTrace.TraceStartup(() => "exited after stdin close code=" + ExitCodeText());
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
            HostTrace.Event("host", "terminated code=" + ExitCodeText());
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "failed while waiting for the Kotlin session to exit", ex);
        }
    }

    /// <summary>
    /// Reads stdout until it closes. Ready and hide lines are handled here; every other line is a protocol message.
    /// </summary>
    /// <returns>The task completes when stdout returns null. A closed stream fails the in-flight request.</returns>
    /// <remarks>
    /// A ready line is ignored unless <c>GetWindowThreadProcessId</c> reports the launched process id.
    /// That check rejects a stale HWND from another process. The parent handle in the line is traced and not stored.
    /// <c>applet-desktop: request-hide</c> raises <see cref="HideRequested"/> and is not treated as JSON.
    /// </remarks>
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
                HostTrace.TraceNavigation(() => "online radio Back requested hide-surface");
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
                // A ready line whose HWND belongs to another process is ignored. The launched pid is the one this session started.
                NativeMethods.GetWindowThreadProcessId(child, out var windowPid);
                if (windowPid != (uint)_process.Id)
                {
                    HostTrace.Event("host", $"HWND {child} belongs to pid {windowPid}, not launched pid={_process.Id}");
                    continue;
                }

                ChildHandle = child;
                HostTrace.TraceStartup(() => $"handshake received child={child} parent={match.Groups["parent"].Value} pid={_process.Id}");
                ChildReady?.Invoke(child);
                continue;
            }

            ProtocolLine?.Invoke(line);
            // A line whose id does not match the in-flight request is logged and left pending. A late line after timeout finds a cleared slot.
            CompletePendingIfMatch(line);
        }
    }

    /// <summary>
    /// Reads stderr until it closes, traces each line, and completes the listening handshake.
    /// </summary>
    /// <returns>The task completes when stderr returns null. It does not fail the in-flight request.</returns>
    /// <remarks>
    /// Progress lines for main entry, runtime configuration, and native init are forwarded to <see cref="_reportStage"/>.
    /// Any line containing <c>applet-desktop: listening</c> completes <see cref="_listening"/> once.
    /// </remarks>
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
            if (line.StartsWith("applet-desktop: progress stage=", StringComparison.Ordinal))
            {
                var stage = line["applet-desktop: progress stage=".Length..].Trim();
                if (stage is "main-entered" or "runtime-configured" or "native-initializing" or "native-ready")
                {
                    ReportStage(stage, null, null);
                }
            }

            if (line.Contains("applet-desktop: listening", StringComparison.Ordinal))
            {
                _listening.TrySetResult(true);
            }
        }
    }

    /// <summary>
    /// Awaits a stream reader so a fault does not become an unobserved task exception.
    /// </summary>
    /// <param name="reader">Stdout or stderr read loop started by <see cref="StartAsync"/>.</param>
    /// <param name="name">Trace label, <c>stdout</c> or <c>stderr</c>.</param>
    /// <returns>The task completes when <paramref name="reader"/> completes. Exceptions are traced.</returns>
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

    /// <summary>
    /// Waits for the process to exit so <see cref="StartAsync"/> can read an exit code after a failed handshake.
    /// </summary>
    /// <returns>The task completes when the process exits or the wait throws. Exceptions are traced.</returns>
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

    /// <summary>
    /// Handles <see cref="Process.Exited"/> after the process has been enabled to raise that event.
    /// </summary>
    /// <param name="sender">The process. Unused.</param>
    /// <param name="e">Empty event args. Unused.</param>
    /// <remarks>
    /// Does nothing while <see cref="_acceptUnexpectedExit"/> is false. Startup and requested stop clear that flag.
    /// When accepted, the method fails the in-flight request and raises <see cref="ExitedUnexpectedly"/> once.
    /// </remarks>
    private void OnProcessExited(object? sender, EventArgs e)
    {
        var code = TryExitCode();
        HostTrace.TraceStartup(() => "Exited event code=" + ExitCodeText(code) + " acceptUnexpected=" + _acceptUnexpectedExit);
        if (!_acceptUnexpectedExit)
        {
            return;
        }

        _acceptUnexpectedExit = false;
        FailPending(new IOException("Kotlin session exited with code " + ExitCodeText(code) + "."));
        ExitedUnexpectedly?.Invoke(code);
    }

    /// <summary>
    /// Forwards a startup stage to the callback stored by the current <see cref="StartAsync"/>.
    /// </summary>
    /// <param name="stage">Stage name such as <c>process-started</c> or a Kotlin progress token.</param>
    /// <param name="deadline">Stopwatch deadline tick, or null when the stage has no clock.</param>
    /// <param name="exitCode">Exit code when the stage is an exit, or null.</param>
    private void ReportStage(string stage, long? deadline, int? exitCode)
    {
        _reportStage?.Invoke(stage, deadline, exitCode);
    }

    /// <summary>
    /// Reads the exit code when the process has already exited.
    /// </summary>
    /// <param name="exitCode">Normalized code, or null when the process is still running or the code is unavailable.</param>
    /// <returns>False when the process has not exited or <see cref="Process.HasExited"/> throws.</returns>
    private bool TrySnapshotExit(out int? exitCode)
    {
        exitCode = null;
        try
        {
            if (!_process.HasExited)
            {
                return false;
            }

            exitCode = NormalizeExitCode(_process.ExitCode);
            return true;
        }
        catch (InvalidOperationException)
        {
            return false;
        }
    }

    /// <summary>
    /// Formats the current exit code for a trace line.
    /// </summary>
    /// <returns>The decimal code, or <c>unavailable</c> when it cannot be read.</returns>
    private string ExitCodeText()
    {
        return ExitCodeText(TryExitCode());
    }

    /// <summary>
    /// Reads and normalizes <see cref="Process.ExitCode"/> when the process has exited.
    /// </summary>
    /// <returns>The code, or null when the process is still running, the code is <see cref="int.MinValue"/>, or the property throws.</returns>
    private int? TryExitCode()
    {
        try
        {
            return _process.HasExited ? NormalizeExitCode(_process.ExitCode) : null;
        }
        catch (InvalidOperationException)
        {
            return null;
        }
    }

    /// <summary>
    /// Formats an already-read exit code.
    /// </summary>
    /// <param name="code">Normalized code, or null when unavailable.</param>
    /// <returns>The decimal code, or <c>unavailable</c>.</returns>
    private static string ExitCodeText(int? code)
    {
        return code is int value ? value.ToString(CultureInfo.InvariantCulture) : "unavailable";
    }

    /// <summary>
    /// Treats <see cref="int.MinValue"/> as an unavailable exit code.
    /// </summary>
    /// <param name="code">Raw <see cref="Process.ExitCode"/>.</param>
    /// <returns>Null for <see cref="int.MinValue"/>; otherwise the same code.</returns>
    /// <remarks>This file does not record which runtime condition produces <see cref="int.MinValue"/>.</remarks>
    private static int? NormalizeExitCode(int code)
    {
        return code == int.MinValue ? null : code;
    }

    /// <summary>
    /// Completes the in-flight request when the JSON line carries its id.
    /// </summary>
    /// <param name="line">One stdout line. Non-JSON and mismatched ids are ignored.</param>
    /// <remarks>
    /// The pending slot is cleared under <see cref="_gate"/> only when it is still this request, so a timeout that already cleared it cannot publish a late line.
    /// </remarks>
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

    /// <summary>
    /// Reads the protocol <c>id</c> from a JSON response line.
    /// </summary>
    /// <param name="line">Candidate stdout line.</param>
    /// <returns>The id, or null when the line is not a <see cref="ProtocolResponse"/>.</returns>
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

    /// <summary>
    /// Drops <paramref name="pending"/> from the in-flight slot when it is still the current request.
    /// </summary>
    /// <param name="pending">The request whose wait was cancelled or timed out. Its completion source is left for the caller to fault.</param>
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

    /// <summary>
    /// Clears the in-flight request and faults its completion source.
    /// </summary>
    /// <param name="exception">Exception observed by <see cref="SendAsync"/>. A second failure is ignored by <see cref="TaskCompletionSource{TResult}.TrySetException(Exception)"/>.</param>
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

    /// <summary>
    /// One protocol request waiting for a stdout line with the same id.
    /// </summary>
    /// <param name="id">Request id written to stdin and matched by <see cref="EngineSession.CompletePendingIfMatch"/>.</param>
    private sealed class PendingRequest(string id)
    {
        /// <summary>Id that the matching JSON response must carry.</summary>
        public string Id { get; } = id;

        /// <summary>Completed with the raw response line, or faulted when the session stops or the stream closes.</summary>
        public TaskCompletionSource<string> Completion { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    }
}

/// <summary>Why <see cref="EngineStartException"/> was thrown from <see cref="EngineSession.StartAsync"/>.</summary>
internal enum StartupFailureKind
{
    /// <summary>A launch failure that is not a timeout, cancellation, or process exit.</summary>
    Other,

    /// <summary>The stderr listening line did not arrive within <c>StartupTimeout</c>.</summary>
    TimedOut,

    /// <summary>The caller token cancelled the handshake wait.</summary>
    Cancelled,

    /// <summary>The process exited before the listening line.</summary>
    Exited,
}

/// <summary>
/// Startup failed before the session was accepting protocol commands.
/// <see cref="Kind"/> tells <see cref="EngineConnection"/> whether to retry.
/// </summary>
internal sealed class EngineStartException : Exception
{
    /// <summary>
    /// Records a startup failure whose kind is known without an inner exception.
    /// </summary>
    /// <param name="message">Text stored as <see cref="Exception.Message"/> and shown in the connection status.</param>
    /// <param name="kind">Classification. Defaults to <see cref="StartupFailureKind.Other"/>.</param>
    public EngineStartException(string message, StartupFailureKind kind = StartupFailureKind.Other) : base(message)
    {
        Kind = kind;
    }

    /// <summary>
    /// Records a startup failure caused by another exception. The kind is <see cref="StartupFailureKind.Other"/>.
    /// </summary>
    /// <param name="message">Text stored as <see cref="Exception.Message"/>.</param>
    /// <param name="innerException">The process or I/O failure.</param>
    public EngineStartException(string message, Exception innerException) : base(message, innerException)
    {
        Kind = StartupFailureKind.Other;
    }

    /// <summary>Classification used by the connection to choose a retry or a terminal status.</summary>
    public StartupFailureKind Kind { get; }
}

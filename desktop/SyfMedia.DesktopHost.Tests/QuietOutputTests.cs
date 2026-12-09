using Xunit;

namespace SyfMedia.DesktopHost.Tests;

/// <summary>
/// Host quiet-output gates. Routine startup lines stay off. Protocol echoes are not copied
/// into the diagnostics sinks. A non-protocol applet line and a profile file still go through.
/// </summary>
public class QuietOutputTests
{
    /// <summary>
    /// Both host controls start at 0.
    /// </summary>
    [Fact]
    public void TraceControlsDefaultToOff()
    {
        Assert.Equal(0, HostTrace.StartupTraceLevel);
        Assert.Equal(0, HostTrace.NavigationTraceLevel);
    }

    /// <summary>
    /// A disabled startup supplier is not called. Raising the control emits the line.
    /// </summary>
    [Fact]
    public void StartupSupplierIsSkippedUntilTheControlIsOn()
    {
        var previous = HostTrace.StartupTraceLevel;
        HostTrace.StartupTraceLevel = 0;
        var evaluated = false;
        HostTrace.TraceStartup(() =>
        {
            evaluated = true;
            return "quiet-startup-off";
        });
        Assert.False(evaluated);

        var seen = new List<string>();
        void Handler(string line) => seen.Add(line);
        HostTrace.LineReady += Handler;
        HostTrace.StartupTraceLevel = 1;
        try
        {
            HostTrace.TraceStartup(() => "quiet-startup-on marker=host");
            Assert.Contains(seen, line => line.Contains("quiet-startup-on", StringComparison.Ordinal));
        }
        finally
        {
            HostTrace.LineReady -= Handler;
            HostTrace.StartupTraceLevel = previous;
        }
    }

    /// <summary>
    /// Progress and listening lines are not copied while startup tracing is off.
    /// A playback-failure line from the applet is still copied. Turning the control on
    /// copies the progress line again.
    /// </summary>
    [Fact]
    public void ProtocolEchoIsQuietAndAFailureLineRemains()
    {
        var previous = HostTrace.StartupTraceLevel;
        HostTrace.StartupTraceLevel = 0;
        var seen = new List<string>();
        void Handler(string line) => seen.Add(line);
        HostTrace.LineReady += Handler;
        try
        {
            HostTrace.AcceptKotlinLine("applet-desktop: progress stage=quiet-progress");
            HostTrace.AcceptKotlinLine("applet-desktop: listening");
            HostTrace.AcceptKotlinLine("playback failed type=quiet-host-probe");
            Assert.DoesNotContain(seen, line => line.Contains("quiet-progress", StringComparison.Ordinal));
            Assert.DoesNotContain(seen, line => line.Contains("applet-desktop: listening", StringComparison.Ordinal));
            Assert.Contains(seen, line => line.Contains("playback failed type=quiet-host-probe", StringComparison.Ordinal));

            HostTrace.StartupTraceLevel = 1;
            HostTrace.AcceptKotlinLine("applet-desktop: progress stage=quiet-progress-on");
            Assert.Contains(seen, line => line.Contains("quiet-progress-on", StringComparison.Ordinal));
        }
        finally
        {
            HostTrace.LineReady -= Handler;
            HostTrace.StartupTraceLevel = previous;
        }
    }

    /// <summary>
    /// A profile file is written while the startup trace control stays at 0,
    /// and that write does not announce the path through the host trace.
    /// </summary>
    [Fact]
    public void ProfileFileDoesNotRequireStartupTracing()
    {
        Assert.Equal(0, HostTrace.StartupTraceLevel);
        var dir = Path.Combine(Path.GetTempPath(), "syf-quiet-profile-" + Guid.NewGuid().ToString("N"));
        var announced = false;
        void Handler(string line)
        {
            if (line.Contains("quiet-profile-label", StringComparison.Ordinal))
            {
                announced = true;
            }
        }

        HostTrace.LineReady += Handler;
        var runtime = new ProfileRuntime(true, "quiet-profile-label", "quiet", dir, post: _ => { });
        try
        {
            runtime.Start();
            runtime.Stop();
            Assert.True(File.Exists(runtime.HostPath));
            Assert.False(announced);
        }
        finally
        {
            HostTrace.LineReady -= Handler;
            if (Directory.Exists(dir))
            {
                Directory.Delete(dir, recursive: true);
            }
        }
    }
}

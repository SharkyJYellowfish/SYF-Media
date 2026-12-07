using System.Diagnostics;
using Xunit;

namespace SyfMedia.DesktopHost.Tests;

/// <summary>
/// Host profiling counters, one outstanding dispatcher probe, the bounded log, and the comparison script.
/// Clocks and posts are supplied by the test.
/// </summary>
public class ProfileTests
{
    /// <summary>
    /// SYF_PROFILE accepts 1 and true. A blank value stays off.
    /// </summary>
    [Fact]
    public void ProfileFlagIsOptIn()
    {
        Assert.False(RunProfile.ProfileRequested(null));
        Assert.False(RunProfile.ProfileRequested("0"));
        Assert.True(RunProfile.ProfileRequested("1"));
        Assert.True(RunProfile.ProfileRequested("TRUE"));
        Assert.Equal("run", RunProfile.SanitizeLabel(null));
        Assert.Equal("baseline-cold", RunProfile.SanitizeLabel("baseline-cold"));
        Assert.Equal("baselinecold", RunProfile.SanitizeLabel("baseline / cold"));
    }

    /// <summary>
    /// The median of a merged histogram is the bucket edge at the combined rank.
    /// </summary>
    [Fact]
    public void HistogramPercentileUsesTheCombinedRank()
    {
        var histogram = new DelayHistogram();
        histogram.Add(10);
        for (var i = 0; i < 99; i++)
        {
            histogram.Add(1_000);
        }

        Assert.Equal(100, histogram.Total);
        Assert.Equal(1_000, histogram.Percentile(0.50));
        Assert.Equal(1_000, histogram.Percentile(0.95));
        Assert.Equal(99, histogram.CopyCounts()[9]);
    }

    /// <summary>
    /// A disabled runtime does not create a file or post a probe.
    /// </summary>
    [Fact]
    public void DisabledProfileDoesNotStart()
    {
        var dir = Path.Combine(Path.GetTempPath(), "syf-profile-" + Guid.NewGuid().ToString("N"));
        var posts = 0;
        var runtime = new ProfileRuntime(false, "off", "s", dir, post: _ => posts++);
        runtime.Start();
        runtime.Tick();
        runtime.PostProbe();
        runtime.Stop();
        Assert.Equal(0, posts);
        Assert.False(File.Exists(runtime.HostPath));
    }

    /// <summary>
    /// The second tick does not post while the first callback is still waiting.
    /// Completing it records the delay from the test clock.
    /// </summary>
    [Fact]
    public void OnlyOneDispatcherProbeIsPosted()
    {
        var dir = Path.Combine(Path.GetTempPath(), "syf-profile-" + Guid.NewGuid().ToString("N"));
        long now = Stopwatch.Frequency;
        Action? pending = null;
        var posts = 0;
        var runtime = new ProfileRuntime(
            true,
            "probe",
            "s",
            dir,
            post: action =>
            {
                posts++;
                pending = action;
            },
            ticks: () => now);
        runtime.Start();
        runtime.PostProbe();
        runtime.PostProbe();
        Assert.Equal(1, posts);
        now += Stopwatch.Frequency;
        pending!.Invoke();
        Assert.Equal(1, runtime.DispatcherDelay.Total);
        Assert.Equal(1_000, runtime.DispatcherDelay.Percentile(0.50));
        runtime.PostProbe();
        Assert.Equal(2, posts);
        runtime.Stop();
    }

    /// <summary>
    /// Pane counters keep visible and hidden drains apart, and the log retains one pending line.
    /// </summary>
    [Fact]
    public void DiagnosticsAndLogStayBounded()
    {
        var counters = new DiagnosticCounters();
        counters.Accepted(3);
        counters.Accepted(8);
        counters.Drain(true, 4, 2, 8, 4, 0);
        counters.Drain(false, 9, 3, 1, 9, 2);
        var json = counters.ToJson(5);
        Assert.Contains("\"accepted\":2", json, StringComparison.Ordinal);
        Assert.Contains("\"pendingHigh\":8", json, StringComparison.Ordinal);
        Assert.Contains("\"drainsVisible\":1", json, StringComparison.Ordinal);
        Assert.Contains("\"drainsHidden\":1", json, StringComparison.Ordinal);
        Assert.Contains("\"paneOmitted\":2", json, StringComparison.Ordinal);
        Assert.Contains("\"debuggerOmitted\":5", json, StringComparison.Ordinal);
        Assert.Contains("\"retainedPeak\":9", json, StringComparison.Ordinal);

        var dir = Path.Combine(Path.GetTempPath(), "syf-profile-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, "profile-host.jsonl");
        var hold = new ManualResetEventSlim(false);
        var log = new ProfileLog(path, hold);
        Assert.True(log.Parked.Wait(2_000));
        log.Publish("{\"kind\":\"sample\"}");
        log.Publish("{\"kind\":\"final\"}");
        Assert.Equal(1, log.Dropped);
        hold.Set();
        Assert.True(log.Stop(2_000));
        var text = File.ReadAllText(path).Trim();
        Assert.Equal("{\"kind\":\"final\"}", text);
    }

    /// <summary>
    /// Two files whose medians would average to the wrong bucket still report the merged rank.
    /// The script prints missing for a metric that is not in the file and does not call a run better.
    /// </summary>
    [Fact]
    public void ComparisonScriptMergesHistogramCounts()
    {
        var dir = Path.Combine(Path.GetTempPath(), "syf-profile-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        var low = Path.Combine(dir, "profile-host-a.jsonl");
        var high = Path.Combine(dir, "profile-host-b.jsonl");
        var candidate = Path.Combine(dir, "profile-host-c.jsonl");
        File.WriteAllText(low, Sample(1, 0, 10) + Environment.NewLine);
        File.WriteAllText(high, Sample(0, 99, 60_000) + Environment.NewLine);
        File.WriteAllText(candidate, Sample(0, 1, 60_000) + Environment.NewLine);
        var script = FindScript();
        var psi = new ProcessStartInfo
        {
            FileName = "powershell",
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        psi.ArgumentList.Add("-NoProfile");
        psi.ArgumentList.Add("-File");
        psi.ArgumentList.Add(script);
        psi.ArgumentList.Add("-Baseline");
        psi.ArgumentList.Add(low + "," + high);
        psi.ArgumentList.Add("-Candidate");
        psi.ArgumentList.Add(candidate);
        using var process = Process.Start(psi);
        Assert.NotNull(process);
        var stdout = process.StandardOutput.ReadToEndAsync();
        var stderr = process.StandardError.ReadToEndAsync();
        Assert.True(process.WaitForExit(10_000));
        var output = stdout.Result;
        var error = stderr.Result;
        Assert.True(process.ExitCode == 0, error + output);
        Assert.Contains("p50=1000", output, StringComparison.Ordinal);
        Assert.Contains("samples=100", output, StringComparison.Ordinal);
        Assert.Contains("missing", output, StringComparison.Ordinal);
        Assert.DoesNotContain("improved", output, StringComparison.OrdinalIgnoreCase);
    }

    private static string Sample(int bucket10, int bucket1000, int elapsedMs)
    {
        var buckets = new long[15];
        buckets[3] = bucket10;
        buckets[9] = bucket1000;
        var count = bucket10 + bucket1000;
        return "{\"kind\":\"final\",\"role\":\"host\",\"elapsedMs\":" + elapsedMs
            + ",\"dispatcher\":{\"count\":" + count + ",\"max\":1000,\"over50\":" + bucket1000
            + ",\"over100\":" + bucket1000 + ",\"over250\":" + bucket1000
            + ",\"buckets\":[" + string.Join(',', buckets) + "]}}";
    }

    private static string FindScript()
    {
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        while (dir != null)
        {
            var candidate = Path.Combine(dir.FullName, "tools", "Compare-Profile.ps1");
            if (File.Exists(candidate))
            {
                return candidate;
            }

            dir = dir.Parent;
        }

        throw new InvalidOperationException("Compare-Profile.ps1 was not found.");
    }
}

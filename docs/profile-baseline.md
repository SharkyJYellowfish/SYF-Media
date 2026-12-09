# Profile baseline

This measures the current desktop host and applet. It does not change logo retrieval, cache sizes, retries, or the diagnostics pane. Leave `SYF_PROFILE` unset for a normal run. Nothing in that mode starts a sampler or a UI probe.

## Enable

Set both variables before starting the host, then start it the usual way:

```text
SYF_PROFILE=1
SYF_PROFILE_LABEL=baseline-cold
```

`SYF_PROFILE=1` or `true` turns measurement on. Any other value, including omitting it, leaves it off. The label is optional. Letters, digits, `.`, `_`, and `-` are kept, up to 40 characters. Anything else becomes `run`.

The host reads the variables at startup and passes them to the applet as environment variables and as `-Dsyf.profile=true` and `-Dsyf.profile.label=...`. Those JVM options are placed before `-cp`.

One startup line in the session log names the two output files. Later summaries are not sent to the diagnostics pane, Visual Studio Output, or the stdout command protocol.

## Output

Directory:

```text
%LOCALAPPDATA%\ScreamingYellowFish\SYF-Media\logs
```

Files for one run, JSON Lines:

```text
profile-host-<session>-<label>.jsonl
profile-applet-<session>-<label>.jsonl
```

`<session>` is the host session id. The applet file uses the same id and label. Each line is flushed on its own, so a crash keeps the earlier samples. Closing the host writes a final host line and waits up to one second. The applet does the same when its protocol loop ends.

The first line of each file is `kind=meta`. It records the UTC start, process id, runtime, and, on the host, the build configuration. The applet meta records the current limits: 64 decoded entries, 4 network slots, 2 disk slots, 5 attempts, retry delays 150 ms then 400 ms, and a UI batch of 8. Later lines are `kind=sample` about every five seconds, `kind=final` at shutdown, and `kind=mark` for a country visit or a screen change.

CPU percentages are core-equivalent. 100 means one logical processor was fully busy during that sample. 200 means two. The host samples its own process and the applet process about once a second: processor time, working set, private bytes, and thread count. The applet also records its own CPU time and committed virtual memory. Those JVM figures are not the host's private-byte counter. .NET allocation and GC are not reported as JVM allocation or GC.

## What is counted

Dispatcher and EDT probes run about every 250 ms from a background timer. Each posts one normal-priority callback. A probe that has not come back yet is not followed by another, so a blocked UI thread does not collect a queue of probes. The summary includes that probe's age while it is still waiting. The delay histogram reports count, max, p50, p95, and p99, plus counts at or above 50, 100, and 250 ms.

The percentile is the upper edge of the histogram bucket that contains that rank. It is at least the true sample and at most the next edge. Bucket edges, in milliseconds, are 1, 2, 5, 10, 20, 50, 100, 250, 500, 1000, 2000, 5000, 10000, 30000, and a final overflow bucket. This is scheduling delay. It is not input-to-paint latency and it is not a frame rate.

Logo counters sit on the loader, the HTTP attempt, and the decode call. They count visits, jobs queued, joined, succeeded, failed, and discarded, HTTP starts and completions, retry attempts and the sum of retry waits, memory hits, misses, and evictions, disk hits, misses, and unusable entries, and decode attempts, successes, failures, and total decode time. An HTTP call with attempt index above zero is an expected retry. A new job for an identity that already took a network slot is a new cycle (`repeatCycles`). `repeatedHttp` counts a non-retry HTTP call for a label that already had one. The label is a hash kept in memory, at most 4096 of them. Past that, `identityOverflow` increases and the new label is not stored. URLs, image bytes, titles, and station request objects are not written.

List-logo HTTP uses the job label hash. Now-playing HTTP is included in the totals without that per-station label. Album-artwork fetches that call `httpFetch` outside the logo attempt helpers are not in these counters.

The host file counts diagnostics lines accepted into the pane, the pending-buffer high water, visible and hidden drains, lines applied, drain time, retained rows and the peak, pane omissions, and debugger-copy omissions. Profile lines are not accepted as diagnostic events.

At most one unpublished summary is kept. A newer one replaces it and increments the dropped count inside the writer. A profiling failure is swallowed and does not stop playback or the session log.

## Comparison

From the repository root, in Windows PowerShell 5.1 or PowerShell 7:

```powershell
powershell -NoProfile -File tools\Compare-Profile.ps1 `
  -Baseline profile-host-OLD-baseline-cold.jsonl, profile-applet-OLD-baseline-cold.jsonl `
  -Candidate profile-host-NEW-baseline-cold.jsonl, profile-applet-NEW-baseline-cold.jsonl
```

Use the full paths under the logs directory. Several files on one side are grouped by host or applet. Each file contributes its last cumulative snapshot. Histogram buckets are added, and percentiles are computed from that sum. The script does not average p50 or p95. Rates are `count / capture minutes`. A missing field is printed as `missing`. The script does not say that one run is better. One network run is noisy, so use the same procedure below before treating a difference as real.

## Baseline procedure

Stop the previous host before each run. Use the same diagnostic-tab visibility and the same Visual Studio debugger visibility for the before and after runs. Do not clear caches as part of a warm run.

1. Set `SYF_PROFILE=1` and `SYF_PROFILE_LABEL` as below.
2. Start the host.
3. Open Belgium.
4. Wait 60 seconds on the station list.
5. Scroll the list in this order, pausing about one second between steps: top, about a quarter of the way down, the middle, about three quarters, the bottom, then back to the top.
6. Select the first visible station and stay on Now Playing for 60 seconds.
7. Return to the Belgium list and repeat step 5 once.
8. Close the host with the window close button so the final summary is written.

Labels:

| Run | Label | How to get it |
| --- | --- | --- |
| Process-cold, disk-warm | `baseline-cold` | Start the host after it was not running. Leave the logo cache in place. |
| Process-warm | `baseline-warm` | After a cold run has been closed, start the host again within a few minutes and repeat the steps. Do not delete the cache. |
| Disk-cold | `baseline-disk-cold` | Follow the backup below, then do a process-cold run. Restore the backup when finished. |

## Disk-cold backup

Station logos are files in:

```text
%LOCALAPPDATA%\ScreamingYellowFish\SYF-Media\logos
```

Track covers, which are not station logos, are in:

```text
%LOCALAPPDATA%\ScreamingYellowFish\SYF-Media\artwork
```

Do this only for a disk-cold run. Stop the host first. Rename the folder, run the procedure, then rename it back. Do not delete it.

```powershell
$root = Join-Path $env:LOCALAPPDATA "ScreamingYellowFish\SYF-Media"
Rename-Item (Join-Path $root "logos") "logos-backup"
# run the disk-cold procedure, then restore:
Rename-Item (Join-Path $root "logos-backup") "logos"
```

To include covers, rename `artwork` to `artwork-backup` the same way and restore it afterwards. A warm or process-cold disk-warm run does not rename either folder.

## Allocation and GC

This instrumentation does not record .NET GC or JVM allocation rates. For the host, use `dotnet-counters` against the host process. For the applet, use JDK Flight Recorder or `jcmd GC.heap_info` against that Java process. Those tools are separate from `SYF_PROFILE`. The existing `SYF_PROFILE_ADDNOTIFY` recording is only the embed-path JFR capture. It is not this baseline.

## Types

Host: `RunProfile`, `ProfileRuntime`, `DelayHistogram`, `ProbeGate`, `DiagnosticCounters`, `ProfileLog`, `ProcessSampler` in `RunProfile.cs`. The pane calls `NoteAccepted` and `NoteDrain`. The session calls `ApplyTo` and `AttachChild`.

Applet: `ProfileSession`, `LogoCounters`, `DelayHistogram`, `ProbeGate`, `ProfileLog` in `ProfileSession.kt`. `StationListLogoLoader.profileGauges` and `LogoUiNotices.count` expose queue depths. They are read from the sampler thread.

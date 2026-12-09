# Compares SYF-Media profile JSON Lines files.
# Requires Windows PowerShell 5.1 or PowerShell 7. No extra modules.
#
# Each file is a cumulative snapshot. This script uses the last sample or final
# line in each file. When several files are given for one side, histogram bucket
# counts are added and percentiles are computed from that sum. Percentile fields
# in the files are not averaged.
#
# A larger or smaller number is not labeled an improvement. One network run is noisy.
param(
    [Parameter(Mandatory = $true)]
    [string[]] $Baseline,
    [Parameter(Mandatory = $true)]
    [string[]] $Candidate
)

$BucketMs = @(1, 2, 5, 10, 20, 50, 100, 250, 500, 1000, 2000, 5000, 10000, 30000, [int]::MaxValue)

function Read-LastSample([string] $path) {
    if (-not (Test-Path -LiteralPath $path)) {
        return $null
    }
    $last = $null
    foreach ($line in [System.IO.File]::ReadLines($path)) {
        if ([string]::IsNullOrWhiteSpace($line)) { continue }
        try {
            $row = $line | ConvertFrom-Json
        } catch {
            continue
        }
        if ($row.kind -eq "sample" -or $row.kind -eq "final" -or $row.kind -eq "meta") {
            if ($null -eq $last) { $last = $row } else {
                foreach ($prop in $row.PSObject.Properties) {
                    $last | Add-Member -NotePropertyName $prop.Name -NotePropertyValue $prop.Value -Force
                }
            }
        }
    }
    return $last
}

function Get-Role([object] $row, [string] $path) {
    if ($null -ne $row -and $row.role) { return [string] $row.role }
    if ($path -match "profile-applet") { return "applet" }
    if ($path -match "profile-host") { return "host" }
    return "unknown"
}

function Combine-Side([string[]] $paths) {
    $groups = @{}
    foreach ($path in $paths) {
        $row = Read-LastSample $path
        $role = Get-Role $row $path
        if (-not $groups.ContainsKey($role)) {
            $groups[$role] = @()
        }
        $groups[$role] += [pscustomobject] @{ Path = $path; Row = $row }
    }
    return $groups
}

function Get-Prop($object, [string] $name) {
    if ($null -eq $object) { return $null }
    $prop = $object.PSObject.Properties[$name]
    if ($null -eq $prop) { return $null }
    return $prop.Value
}

function Format-Value($value) {
    if ($null -eq $value) { return "missing" }
    return [string] $value
}

function Get-Percentile([long[]] $counts, [double] $quantile) {
    $total = 0L
    foreach ($count in $counts) { $total += $count }
    if ($total -le 0) { return $null }
    $target = [long] [math]::Ceiling($quantile * $total)
    if ($target -lt 1) { $target = 1 }
    $cumulative = 0L
    for ($i = 0; $i -lt $counts.Length; $i++) {
        $cumulative += $counts[$i]
        if ($cumulative -ge $target) {
            return $BucketMs[$i]
        }
    }
    return $BucketMs[$BucketMs.Length - 1]
}

function Merge-Buckets($rows, [string] $path) {
    $merged = $null
    $samples = 0
    foreach ($entry in $rows) {
        $node = $entry.Row
        foreach ($part in $path.Split(".")) {
            $node = Get-Prop $node $part
            if ($null -eq $node) { break }
        }
        $buckets = Get-Prop $node "buckets"
        if ($null -eq $buckets) { continue }
        $samples++
        if ($null -eq $merged) {
            $merged = @()
            foreach ($value in $buckets) { $merged += [long] $value }
        } else {
            for ($i = 0; $i -lt $merged.Count; $i++) {
                if ($i -lt @($buckets).Count) { $merged[$i] += [long] $buckets[$i] }
            }
        }
    }
    return [pscustomobject] @{ Counts = $merged; Files = $samples }
}

function Merge-Field($rows, [string] $path, [string] $field) {
    $sum = $null
    foreach ($entry in $rows) {
        $node = $entry.Row
        foreach ($part in $path.Split(".")) {
            $node = Get-Prop $node $part
            if ($null -eq $node) { break }
        }
        $value = Get-Prop $node $field
        if ($null -eq $value) { continue }
        if ($null -eq $sum) { $sum = [double] $value } else { $sum += [double] $value }
    }
    return $sum
}

function Show-Histogram($title, $baselineRows, $candidateRows, [string] $path) {
    $base = Merge-Buckets $baselineRows $path
    $cand = Merge-Buckets $candidateRows $path
    Write-Output ""
    Write-Output $title
    if ($null -eq $base.Counts -and $null -eq $cand.Counts) {
        Write-Output "  missing"
        return
    }
    foreach ($pair in @(
            @{ Name = "baseline"; Merge = $base; Rows = $baselineRows },
            @{ Name = "candidate"; Merge = $cand; Rows = $candidateRows })) {
        $counts = $pair.Merge.Counts
        if ($null -eq $counts) {
            Write-Output ("  {0}: missing" -f $pair.Name)
            continue
        }
        $longs = [long[]] $counts
        $p50 = Get-Percentile $longs 0.50
        $p95 = Get-Percentile $longs 0.95
        $p99 = Get-Percentile $longs 0.99
        $samples = Merge-Field $pair.Rows $path "count"
        $over50 = Merge-Field $pair.Rows $path "over50"
        $over100 = Merge-Field $pair.Rows $path "over100"
        $over250 = Merge-Field $pair.Rows $path "over250"
        $max = Merge-Field $pair.Rows $path "max"
        Write-Output ("  {0}: files={1} samples={2} p50={3} p95={4} p99={5} max={6} over50={7} over100={8} over250={9}" -f `
                $pair.Name, $pair.Merge.Files, (Format-Value $samples), (Format-Value $p50), (Format-Value $p95), (Format-Value $p99), `
                (Format-Value $max), (Format-Value $over50), (Format-Value $over100), (Format-Value $over250))
    }
}

function Show-Number($title, $baselineRows, $candidateRows, [string] $path, [string] $rateName) {
    function Leaf($rows) {
        $sum = $null
        $elapsed = 0.0
        $seen = 0
        foreach ($entry in $rows) {
            $node = $entry.Row
            foreach ($part in $path.Split(".")) {
                $node = Get-Prop $node $part
                if ($null -eq $node) { break }
            }
            $ms = Get-Prop $entry.Row "elapsedMs"
            if ($null -ne $ms) { $elapsed += [double] $ms }
            if ($null -eq $node) { continue }
            $seen++
            if ($null -eq $sum) { $sum = [double] $node } else { $sum += [double] $node }
        }
        return [pscustomobject] @{ Sum = $sum; ElapsedMs = $elapsed; Seen = $seen }
    }
    $base = Leaf $baselineRows
    $cand = Leaf $candidateRows
    $baseText = Format-Value $base.Sum
    $candText = Format-Value $cand.Sum
    $baseRate = "missing"
    $candRate = "missing"
    if ($null -ne $base.Sum -and $base.ElapsedMs -gt 0) {
        $baseRate = "{0:0.###}/min" -f ($base.Sum / ($base.ElapsedMs / 60000.0))
    }
    if ($null -ne $cand.Sum -and $cand.ElapsedMs -gt 0) {
        $candRate = "{0:0.###}/min" -f ($cand.Sum / ($cand.ElapsedMs / 60000.0))
    }
    Write-Output ("{0}: baseline={1} ({2}) candidate={3} ({4}) files={5}/{6}" -f `
            $title, $baseText, $baseRate, $candText, $candRate, $base.Seen, $cand.Seen)
}

function Show-Role($role, $baselineRows, $candidateRows) {
    Write-Output ""
    Write-Output "=== $role ==="
    $baseElapsed = 0.0
    $candElapsed = 0.0
    foreach ($entry in $baselineRows) {
        $ms = Get-Prop $entry.Row "elapsedMs"
        if ($null -ne $ms) { $baseElapsed += [double] $ms }
    }
    foreach ($entry in $candidateRows) {
        $ms = Get-Prop $entry.Row "elapsedMs"
        if ($null -ne $ms) { $candElapsed += [double] $ms }
    }
    Write-Output ("capture: baseline={0:0.###}s files={1} candidate={2:0.###}s files={3}" -f `
            ($baseElapsed / 1000.0), $baselineRows.Count, ($candElapsed / 1000.0), $candidateRows.Count)
    Write-Output "Rates use that capture duration. Equal procedure and visibility are required before treating a difference as real."
    Write-Output "This report does not decide that one run is better."

    if ($role -eq "host") {
        Show-Histogram "WPF dispatcher scheduling delay (ms, bucket upper edge)" $baselineRows $candidateRows "dispatcher"
        Show-Number "diagnostics accepted" $baselineRows $candidateRows "diagnostics.accepted" "accepted"
        Show-Number "diagnostics pending high" $baselineRows $candidateRows "diagnostics.pendingHigh" "pending"
        Show-Number "visible drain max ms" $baselineRows $candidateRows "diagnostics.drainMaxVisibleMs" "drain"
        Show-Number "hidden drain max ms" $baselineRows $candidateRows "diagnostics.drainMaxHiddenMs" "drain"
        Show-Number "pane omissions" $baselineRows $candidateRows "diagnostics.paneOmitted" "omitted"
        Show-Number "debugger omissions" $baselineRows $candidateRows "diagnostics.debuggerOmitted" "omitted"
        Show-Number "host cpu peak %" $baselineRows $candidateRows "process.peakCpuPercent" "cpu"
        Show-Number "host working set peak" $baselineRows $candidateRows "process.peakWorkingSet" "bytes"
        Show-Number "host private bytes peak" $baselineRows $candidateRows "process.peakPrivate" "bytes"
        Show-Number "applet cpu peak %" $baselineRows $candidateRows "appletProcess.peakCpuPercent" "cpu"
        Show-Number "applet working set peak" $baselineRows $candidateRows "appletProcess.peakWorkingSet" "bytes"
        Show-Number "applet private bytes peak" $baselineRows $candidateRows "appletProcess.peakPrivate" "bytes"
    } else {
        Show-Histogram "Swing EDT scheduling delay (ms, bucket upper edge)" $baselineRows $candidateRows "edt"
        Show-Number "logo successes" $baselineRows $candidateRows "logo.jobsSucceeded" "success"
        Show-Number "logo failures" $baselineRows $candidateRows "logo.jobsFailed" "fail"
        Show-Number "http started" $baselineRows $candidateRows "logo.httpStarted" "http"
        Show-Number "memory hits" $baselineRows $candidateRows "logo.memoryHits" "hit"
        Show-Number "memory misses" $baselineRows $candidateRows "logo.memoryMisses" "miss"
        Show-Number "disk hits" $baselineRows $candidateRows "logo.diskHits" "hit"
        Show-Number "disk misses" $baselineRows $candidateRows "logo.diskMisses" "miss"
        Show-Number "disk unusable" $baselineRows $candidateRows "logo.diskUnusable" "unusable"
        Show-Number "decodes" $baselineRows $candidateRows "logo.decodeAttempts" "decode"
        Show-Number "evictions" $baselineRows $candidateRows "logo.memoryEvictions" "evict"
        Show-Number "repeated http" $baselineRows $candidateRows "logo.repeatedHttp" "repeat"
        Show-Number "repeated decodes" $baselineRows $candidateRows "logo.repeatedDecodes" "repeat"
        Show-Number "retry attempts" $baselineRows $candidateRows "logo.retryAttempts" "retry"
        Show-Number "peak network" $baselineRows $candidateRows "logo.peakNetwork" "peak"
        Show-Number "peak visible queue" $baselineRows $candidateRows "logo.peakVisible" "peak"
        Show-Number "peak background queue" $baselineRows $candidateRows "logo.peakBackground" "peak"
        Show-Number "peak delayed retries" $baselineRows $candidateRows "logo.peakDelayedRetries" "peak"
        Show-Number "peak ui pending" $baselineRows $candidateRows "logo.peakUiPending" "peak"
        Show-Number "identity overflow" $baselineRows $candidateRows "logo.identityOverflow" "overflow"
        Show-Number "applet cpu sample" $baselineRows $candidateRows "process.cpuPercent" "cpu"
    }
}

function Expand-Paths([string[]] $paths) {
    $expanded = @()
    foreach ($path in $paths) {
        foreach ($part in ($path -split ',')) {
            $trimmed = $part.Trim()
            if ($trimmed.Length -gt 0) { $expanded += $trimmed }
        }
    }
    return $expanded
}

$baseGroups = Combine-Side (Expand-Paths $Baseline)
$candGroups = Combine-Side (Expand-Paths $Candidate)
$roles = @($baseGroups.Keys + $candGroups.Keys) | Select-Object -Unique
Write-Output "SYF-Media profile comparison"
Write-Output "CPU, where present, is core-equivalent: 100 means one logical processor."
Write-Output "UI figures are dispatcher scheduling delay, not input-to-paint latency or frame rate."
foreach ($role in $roles) {
    $baseRows = @()
    $candRows = @()
    if ($baseGroups.ContainsKey($role)) { $baseRows = @($baseGroups[$role]) }
    if ($candGroups.ContainsKey($role)) { $candRows = @($candGroups[$role]) }
    Show-Role $role $baseRows $candRows
}

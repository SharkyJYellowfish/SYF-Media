/**
 * Opt-in measurement for a profiling run.
 * Ordinary launches leave [enabled] false and do not start timers.
 *
 * Enable with SYF_PROFILE=1 or -Dsyf.profile=true. SYF_PROFILE_LABEL, or
 * -Dsyf.profile.label, names the run. Summaries are JSON Lines under the
 * session log directory. They are not written to stderr.
 */
package com.screamingyellowfish.media.applet.desktop

import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities

/** Inclusive upper edges, in milliseconds, for [DelayHistogram]. The last edge is the overflow bucket. */
internal val PROFILE_BUCKET_MS = longArrayOf(
    1, 2, 5, 10, 20, 50, 100, 250, 500, 1_000, 2_000, 5_000, 10_000, 30_000, Int.MAX_VALUE.toLong(),
)

/**
 * Whether this process was asked to profile.
 * [property] is `syf.profile`. [env] is `SYF_PROFILE`. `1` and `true` enable it.
 */
internal fun profileRequested(env: String?, property: String?): Boolean {
    if (property == "true") {
        return true
    }
    return env == "1" || env.equals("true", ignoreCase = true)
}

/**
 * Counts of delay samples in [PROFILE_BUCKET_MS].
 * A percentile is the upper edge of the bucket that contains that rank.
 * That value is at least the true sample and at most the next edge. It is not a frame time.
 */
internal class DelayHistogram {
    private val gate = Any()
    private val counts = LongArray(PROFILE_BUCKET_MS.size)

    /** Samples recorded. */
    var total: Long = 0
        private set

    /** Largest sample, or 0 when [total] is 0. */
    var max: Long = 0
        private set

    /** Samples at least 50 ms. */
    var over50: Long = 0
        private set

    /** Samples at least 100 ms. */
    var over100: Long = 0
        private set

    /** Samples at least 250 ms. */
    var over250: Long = 0
        private set

    /** Records [delayMs]. Negative values are treated as 0. */
    fun add(delayMs: Long) = synchronized(gate) {
        val delay = if (delayMs < 0) 0 else delayMs
        var index = PROFILE_BUCKET_MS.size - 1
        for (i in PROFILE_BUCKET_MS.indices) {
            if (delay <= PROFILE_BUCKET_MS[i]) {
                index = i
                break
            }
        }
        counts[index]++
        total++
        if (delay > max) {
            max = delay
        }
        if (delay >= 50) {
            over50++
        }
        if (delay >= 100) {
            over100++
        }
        if (delay >= 250) {
            over250++
        }
    }

    /**
     * Upper edge of the bucket at rank ceil([quantile] * [total]).
     * [quantile] is 0.5, 0.95, or 0.99. Returns null when no samples exist.
     */
    fun percentile(quantile: Double): Long? = synchronized(gate) {
        if (total <= 0) {
            return null
        }
        val target = kotlin.math.ceil(quantile * total).toLong().coerceAtLeast(1)
        var cumulative = 0L
        for (i in counts.indices) {
            cumulative += counts[i]
            if (cumulative >= target) {
                return PROFILE_BUCKET_MS[i]
            }
        }
        return PROFILE_BUCKET_MS.last()
    }

    /** Copy of the bucket counts, in [PROFILE_BUCKET_MS] order. */
    fun copyCounts(): LongArray = synchronized(gate) { counts.copyOf() }
}

/**
 * One posted UI probe. A second [tryAcquire] fails until [complete].
 * The scheduler must not queue another callback while this one is outstanding.
 */
internal class ProbeGate {
    private val startedNs = AtomicLong(0)

    /** Marks [nowNs] as the post time. False when a probe is already outstanding. */
    fun tryAcquire(nowNs: Long): Boolean = startedNs.compareAndSet(0, nowNs)

    /**
     * Clears the outstanding probe and returns the elapsed milliseconds.
     * Returns null when nothing was outstanding.
     */
    fun complete(nowNs: Long): Long? {
        val start = startedNs.getAndSet(0)
        if (start == 0L) {
            return null
        }
        return (nowNs - start) / 1_000_000L
    }

    /** Age of the outstanding probe, or null when none is posted. */
    fun ageMs(nowNs: Long): Long? {
        val start = startedNs.get()
        if (start == 0L) {
            return null
        }
        return (nowNs - start) / 1_000_000L
    }
}

/**
 * Logo counters. Callers that already hold the loader lock may call these
 * methods. The adders do not take that lock.
 */
internal class LogoCounters {
    val visitsStarted = AtomicLong()
    val visitsEnded = AtomicLong()
    val jobsQueued = AtomicLong()
    val jobsJoined = AtomicLong()
    val jobsSucceeded = AtomicLong()
    val jobsFailed = AtomicLong()
    val jobsDiscarded = AtomicLong()
    val httpStarted = AtomicLong()
    val httpCompleted = AtomicLong()
    val retryAttempts = AtomicLong()
    val retryWaitMs = AtomicLong()
    val memoryHits = AtomicLong()
    val memoryMisses = AtomicLong()
    val memoryEvictions = AtomicLong()
    val diskHits = AtomicLong()
    val diskMisses = AtomicLong()
    val diskUnusable = AtomicLong()
    val decodeAttempts = AtomicLong()
    val decodeSuccesses = AtomicLong()
    val decodeFailures = AtomicLong()
    val decodeNs = AtomicLong()
    val repeatCycles = AtomicLong()
    val repeatedHttp = AtomicLong()
    val repeatedDecodes = AtomicLong()
    val identityOverflow = AtomicLong()

    private val activeNetwork = AtomicInteger()
    private val visiblePending = AtomicInteger()
    private val backgroundPending = AtomicInteger()
    private val delayedRetries = AtomicInteger()
    private val uiPending = AtomicInteger()
    private val peakNetwork = AtomicInteger()
    private val peakVisible = AtomicInteger()
    private val peakBackground = AtomicInteger()
    private val peakRetries = AtomicInteger()
    private val peakUi = AtomicInteger()

    private val identities = HashMap<Int, IdentityUse>()
    private val identityLock = Any()

    val jobDurations = DelayHistogram()
    val decodeDurations = DelayHistogram()

    /** A new job for an identity that already took a network slot in this process. */
    fun repeatCycle() {
        repeatCycles.incrementAndGet()
    }

    /**
     * One HTTP call. [retry] is an expected later attempt of the same retrieval,
     * not a new job. [identity] is null when the caller has no stable label.
     * The map keeps at most [IDENTITY_CAP] labels and does not store the label text.
     */
    fun http(retry: Boolean, identity: Int?) {
        httpStarted.incrementAndGet()
        if (identity == null) {
            return
        }
        synchronized(identityLock) {
            val use = identities[identity]
            if (use == null) {
                if (identities.size >= IDENTITY_CAP) {
                    identityOverflow.incrementAndGet()
                    return
                }
                identities[identity] = IdentityUse(http = 1, decodes = 0)
            } else {
                use.http++
                if (!retry && use.http > 1) {
                    repeatedHttp.incrementAndGet()
                }
            }
        }
    }

    fun httpDone() {
        httpCompleted.incrementAndGet()
    }

    /** A successful decode of a label already recorded. Does not change the attempt totals. */
    fun noteDecodeIdentity(identity: Int) {
        synchronized(identityLock) {
            val use = identities[identity]
            if (use == null) {
                if (identities.size >= IDENTITY_CAP) {
                    identityOverflow.incrementAndGet()
                    return
                }
                identities[identity] = IdentityUse(http = 0, decodes = 1)
            } else {
                use.decodes++
                if (use.decodes > 1) {
                    repeatedDecodes.incrementAndGet()
                }
            }
        }
    }

    /** One decode. [elapsedNs] is monotonic. [identity] counts a repeated success. */
    fun decode(ok: Boolean, elapsedNs: Long, identity: Int?) {
        decodeAttempts.incrementAndGet()
        if (ok) {
            decodeSuccesses.incrementAndGet()
        } else {
            decodeFailures.incrementAndGet()
        }
        decodeNs.addAndGet(elapsedNs.coerceAtLeast(0))
        decodeDurations.add(elapsedNs / 1_000_000L)
        if (!ok || identity == null) {
            return
        }
        synchronized(identityLock) {
            val use = identities[identity]
            if (use == null) {
                if (identities.size >= IDENTITY_CAP) {
                    identityOverflow.incrementAndGet()
                    return
                }
                identities[identity] = IdentityUse(http = 0, decodes = 1)
            } else {
                use.decodes++
                if (use.decodes > 1) {
                    repeatedDecodes.incrementAndGet()
                }
            }
        }
    }

    /** Remembers the latest gauge sample and its peak. */
    fun gauges(network: Int, visible: Int, background: Int, retries: Int, ui: Int) {
        activeNetwork.set(network)
        visiblePending.set(visible)
        backgroundPending.set(background)
        delayedRetries.set(retries)
        uiPending.set(ui)
        raise(peakNetwork, network)
        raise(peakVisible, visible)
        raise(peakBackground, background)
        raise(peakRetries, retries)
        raise(peakUi, ui)
    }

    fun jobFinished(success: Boolean, elapsedMs: Long) {
        if (success) {
            jobsSucceeded.incrementAndGet()
        } else {
            jobsFailed.incrementAndGet()
        }
        if (elapsedMs >= 0) {
            jobDurations.add(elapsedMs)
        }
    }

    /** JSON object fields for the latest counter values. */
    fun jsonFields(): String {
        return buildString {
            append("\"visitsStarted\":").append(visitsStarted.get())
            append(",\"visitsEnded\":").append(visitsEnded.get())
            append(",\"jobsQueued\":").append(jobsQueued.get())
            append(",\"jobsJoined\":").append(jobsJoined.get())
            append(",\"jobsSucceeded\":").append(jobsSucceeded.get())
            append(",\"jobsFailed\":").append(jobsFailed.get())
            append(",\"jobsDiscarded\":").append(jobsDiscarded.get())
            append(",\"httpStarted\":").append(httpStarted.get())
            append(",\"httpCompleted\":").append(httpCompleted.get())
            append(",\"retryAttempts\":").append(retryAttempts.get())
            append(",\"retryWaitMs\":").append(retryWaitMs.get())
            append(",\"memoryHits\":").append(memoryHits.get())
            append(",\"memoryMisses\":").append(memoryMisses.get())
            append(",\"memoryEvictions\":").append(memoryEvictions.get())
            append(",\"diskHits\":").append(diskHits.get())
            append(",\"diskMisses\":").append(diskMisses.get())
            append(",\"diskUnusable\":").append(diskUnusable.get())
            append(",\"decodeAttempts\":").append(decodeAttempts.get())
            append(",\"decodeSuccesses\":").append(decodeSuccesses.get())
            append(",\"decodeFailures\":").append(decodeFailures.get())
            append(",\"decodeNs\":").append(decodeNs.get())
            append(",\"repeatCycles\":").append(repeatCycles.get())
            append(",\"repeatedHttp\":").append(repeatedHttp.get())
            append(",\"repeatedDecodes\":").append(repeatedDecodes.get())
            append(",\"identityOverflow\":").append(identityOverflow.get())
            append(",\"activeNetwork\":").append(activeNetwork.get())
            append(",\"peakNetwork\":").append(peakNetwork.get())
            append(",\"visiblePending\":").append(visiblePending.get())
            append(",\"peakVisible\":").append(peakVisible.get())
            append(",\"backgroundPending\":").append(backgroundPending.get())
            append(",\"peakBackground\":").append(peakBackground.get())
            append(",\"delayedRetries\":").append(delayedRetries.get())
            append(",\"peakDelayedRetries\":").append(peakRetries.get())
            append(",\"uiPending\":").append(uiPending.get())
            append(",\"peakUiPending\":").append(peakUi.get())
            append(",\"jobDuration\":").append(jobDurations.toJson())
            append(",\"decodeDuration\":").append(decodeDurations.toJson())
        }
    }

    private fun raise(peak: AtomicInteger, value: Int) {
        while (true) {
            val current = peak.get()
            if (value <= current || peak.compareAndSet(current, value)) {
                return
            }
        }
    }

    private class IdentityUse(var http: Int, var decodes: Int)
}

/** How many distinct logo labels [LogoCounters] remembers. Further labels increment identityOverflow. */
internal const val IDENTITY_CAP = 4096

/**
 * Appends JSON Lines. At most one summary waits to be written.
 * A newer summary replaces an unwritten one and counts the replacement in [dropped].
 */
internal class ProfileLog(
    private val path: Path,
    private val hold: java.util.concurrent.CountDownLatch? = null,
) {
    /** Counts down when [hold] is set and the writer is waiting on it. */
    val parked = java.util.concurrent.CountDownLatch(1)
    private val gate = Any()
    private val closed = AtomicBoolean(false)
    private var pending: String? = null
    private var writerRunning = false

    /** Summaries discarded because a previous line had not been written yet. */
    val dropped = AtomicLong()

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "syf-profile-log").apply { isDaemon = true }
    }

    init {
        Files.createDirectories(path.parent)
        if (hold != null) {
            writerRunning = true
            worker.execute { drain() }
        }
    }

    /** Queues [line]. The caller does not wait. A closed log drops the line. */
    fun publish(line: String) {
        if (closed.get()) {
            return
        }
        synchronized(gate) {
            if (pending != null) {
                dropped.incrementAndGet()
            }
            pending = line
            if (!writerRunning) {
                writerRunning = true
                worker.execute { drain() }
            }
        }
    }

    /**
     * Stops the worker after the current line.
     * Waits at most [waitMs]. Returns false when that wait expires.
     */
    fun stop(waitMs: Long): Boolean {
        closed.set(true)
        worker.shutdown()
        return worker.awaitTermination(waitMs, TimeUnit.MILLISECONDS)
    }

    private fun drain() {
        if (hold != null) {
            parked.countDown()
            hold.await()
        }
        while (true) {
            val line = synchronized(gate) {
                val next = pending
                pending = null
                if (next == null) {
                    writerRunning = false
                }
                next
            } ?: return
            try {
                Files.writeString(
                    path,
                    line + "\n",
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND,
                )
            } catch (_: Exception) {
            }
        }
    }
}

private fun DelayHistogram.toJson(): String {
    val counts = copyCounts().joinToString(",")
    val p50 = percentile(0.50)?.toString() ?: "null"
    val p95 = percentile(0.95)?.toString() ?: "null"
    val p99 = percentile(0.99)?.toString() ?: "null"
    return "{\"count\":$total,\"max\":$max,\"over50\":$over50,\"over100\":$over100,\"over250\":$over250," +
        "\"p50\":$p50,\"p95\":$p95,\"p99\":$p99,\"buckets\":[$counts]}"
}

/**
 * Process-wide applet profile. [enabled] is fixed at class initialization.
 * When it is false, the methods return without allocating a line or starting a timer.
 */
internal object ProfileSession {
    /** True when SYF_PROFILE or syf.profile asked for this run. */
    val enabled: Boolean = profileRequested(
        System.getenv("SYF_PROFILE"),
        System.getProperty("syf.profile"),
    )

    /** Owner label, restricted to letters, digits, and . _ -. */
    val label: String = sanitizeLabel(
        System.getProperty("syf.profile.label") ?: System.getenv("SYF_PROFILE_LABEL"),
    )

    /** Logo counters. Unused while [enabled] is false. */
    val logos = LogoCounters()

    /** EDT scheduling delay. Not input-to-paint latency. */
    val edtDelay = DelayHistogram()

    private val edtProbe = ProbeGate()
    private val startedUtc = Instant.now().toString()
    private val startedNs = System.nanoTime()
    private val writing = AtomicBoolean(false)
    private var log: ProfileLog? = null
    private var scheduler = null as java.util.concurrent.ScheduledExecutorService?
    private var session = "0"
    private var lastCpuNs = 0L
    private var lastCpuWallNs = 0L

    /** Starts timers when [enabled]. [sessionId] matches the host session argument. */
    fun start(sessionId: String) {
        if (!enabled || log != null) {
            return
        }
        session = sessionId.filter { it.isLetterOrDigit() }.take(16).ifEmpty { "0" }
        val dir = Path.of(
            System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: ".",
            "ScreamingYellowFish",
            "SYF-Media",
            "logs",
        )
        val file = dir.resolve("profile-applet-$session-$label.jsonl")
        log = try {
            ProfileLog(file)
        } catch (ex: Exception) {
            DesktopTrace.event("profile unavailable", ex.javaClass.simpleName)
            return
        }
        log?.publish(metaLine(file))
        DesktopTrace.event("profile output", "applet=$file")
        val pool = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "syf-profile").apply { isDaemon = true }
        }
        scheduler = pool
        pool.scheduleAtFixedRate({ probeEdt() }, 250, 250, TimeUnit.MILLISECONDS)
        pool.scheduleAtFixedRate({ sampleProcess() }, 1, 1, TimeUnit.SECONDS)
        pool.scheduleAtFixedRate({ writeSample("sample") }, 5, 5, TimeUnit.SECONDS)
    }

    /** Writes one final sample and waits up to one second. A second call does nothing. */
    fun finish() {
        if (!enabled) {
            return
        }
        val pool = scheduler ?: return
        scheduler = null
        try {
            pool.shutdown()
            writeSample("final")
            log?.stop(1_000)
        } catch (_: Exception) {
        }
        try {
            pool.awaitTermination(1, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
    }

    /** One navigation or visit phase. [detail] is a short token, not a title or address. */
    fun mark(kind: String, detail: String) {
        if (!enabled) {
            return
        }
        val safeKind = kind.filter { it.isLetterOrDigit() || it == '-' }.take(24)
        val safeDetail = detail.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40)
        log?.publish(
            "{\"kind\":\"mark\",\"utc\":\"${Instant.now()}\",\"mark\":\"$safeKind\",\"detail\":\"$safeDetail\"}",
        )
    }

    fun visitStarted() {
        if (enabled) logos.visitsStarted.incrementAndGet()
    }

    fun visitEnded() {
        if (enabled) logos.visitsEnded.incrementAndGet()
    }

    fun jobQueued() {
        if (enabled) logos.jobsQueued.incrementAndGet()
    }

    fun jobJoined() {
        if (enabled) logos.jobsJoined.incrementAndGet()
    }

    fun jobDiscarded() {
        if (enabled) logos.jobsDiscarded.incrementAndGet()
    }

    fun jobFinished(success: Boolean, elapsedMs: Long) {
        if (enabled) logos.jobFinished(success, elapsedMs)
    }

    fun memoryHit() {
        if (enabled) logos.memoryHits.incrementAndGet()
    }

    fun memoryMiss() {
        if (enabled) logos.memoryMisses.incrementAndGet()
    }

    fun memoryEvict() {
        if (enabled) logos.memoryEvictions.incrementAndGet()
    }

    fun diskHit() {
        if (enabled) logos.diskHits.incrementAndGet()
    }

    fun diskMiss() {
        if (enabled) logos.diskMisses.incrementAndGet()
    }

    fun diskUnusable() {
        if (enabled) logos.diskUnusable.incrementAndGet()
    }

    fun retryScheduled(delayMs: Long) {
        if (!enabled) {
            return
        }
        logos.retryAttempts.incrementAndGet()
        logos.retryWaitMs.addAndGet(delayMs.coerceAtLeast(0))
    }

    fun repeatCycle() {
        if (enabled) logos.repeatCycle()
    }

    /** Records a repeated successful decode for [identity] without counting another attempt. */
    fun noteDecodeIdentity(identity: Int) {
        if (enabled) logos.noteDecodeIdentity(identity)
    }

    /**
     * Times one HTTP call when profiling. [retry] is an expected attempt after the first.
     * [identity] is a label hash, or null.
     */
    inline fun <T> timeHttp(retry: Boolean, identity: Int?, block: () -> T): T {
        if (!enabled) {
            return block()
        }
        logos.http(retry, identity)
        try {
            return block()
        } finally {
            logos.httpDone()
        }
    }

    private fun probeEdt() {
        val now = System.nanoTime()
        val age = edtProbe.ageMs(now)
        if (age != null) {
            return
        }
        if (!edtProbe.tryAcquire(now)) {
            return
        }
        try {
            SwingUtilities.invokeLater {
                val delay = edtProbe.complete(System.nanoTime())
                if (delay != null) {
                    edtDelay.add(delay)
                }
            }
        } catch (_: Exception) {
            edtProbe.complete(System.nanoTime())
        }
    }

    private fun sampleProcess() {
        try {
            stationListLogos.profileGauges()?.let { gauges ->
                logos.gauges(gauges[0], gauges[1], gauges[2], gauges[3], gauges[4])
            }
        } catch (_: Exception) {
        }
    }

    private fun writeSample(kind: String) {
        val sink = log ?: return
        if (!writing.compareAndSet(false, true)) {
            return
        }
        try {
            val outstanding = edtProbe.ageMs(System.nanoTime())
            val cpu = cpuSample()
            sink.publish(
                "{\"kind\":\"$kind\",\"utc\":\"${Instant.now()}\",\"elapsedMs\":${(System.nanoTime() - startedNs) / 1_000_000L}," +
                    "\"edt\":${edtDelay.toJson()},\"edtOutstandingMs\":${outstanding?.toString() ?: "null"}," +
                    "\"logo\":{${logos.jsonFields()}},\"process\":{$cpu}}",
            )
        } catch (_: Exception) {
        } finally {
            writing.set(false)
        }
    }

    private fun cpuSample(): String {
        return try {
            val os = ManagementFactory.getOperatingSystemMXBean()
            val cpuNs = if (os is com.sun.management.OperatingSystemMXBean) os.processCpuTime else -1L
            val committed = if (os is com.sun.management.OperatingSystemMXBean) os.committedVirtualMemorySize else -1L
            val now = System.nanoTime()
            val wall = now - lastCpuWallNs
            val used = if (cpuNs >= 0 && lastCpuNs > 0 && wall > 0) {
                ((cpuNs - lastCpuNs).toDouble() / wall.toDouble()) * 100.0
            } else {
                -1.0
            }
            if (cpuNs >= 0) {
                lastCpuNs = cpuNs
                lastCpuWallNs = now
            }
            val threads = ManagementFactory.getThreadMXBean().threadCount
            "\"cpuPercent\":$used,\"cpuConvention\":\"100 means one logical processor\"," +
                "\"committedVirtualBytes\":$committed,\"threads\":$threads," +
                "\"note\":\"working set and private bytes are sampled by the host process\""
        } catch (_: Exception) {
            "\"cpuPercent\":null,\"note\":\"process metrics unavailable\""
        }
    }

    private fun metaLine(file: Path): String {
        val runtime = System.getProperty("java.version") ?: ""
        return "{\"kind\":\"meta\",\"role\":\"applet\",\"utc\":\"$startedUtc\",\"label\":\"$label\",\"session\":\"$session\"," +
            "\"pid\":${ProcessHandle.current().pid()},\"runtime\":${jsonString(runtime)},\"file\":${jsonString(file.toString())}," +
            "\"decodedCacheEntries\":64,\"networkSlots\":$STATION_LIST_LOGO_REQUESTS," +
            "\"diskSlots\":$STATION_LIST_LOGO_DISK_REQUESTS,\"attempts\":5,\"retryDelayMs\":[150,400]," +
            "\"uiBatch\":$STATION_LIST_LOGO_UI_BATCH," +
            "\"bucketsMs\":[${PROFILE_BUCKET_MS.joinToString(",")}]," +
            "\"limits\":\"EDT probe is scheduling delay, not input-to-paint or frame rate. " +
            "Percentiles are histogram upper edges. Identity tracking keeps $IDENTITY_CAP labels.\"}"
    }
}

private fun sanitizeLabel(raw: String?): String {
    val cleaned = raw.orEmpty().filter { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }.take(40)
    return cleaned.ifEmpty { "run" }
}

private fun jsonString(value: String): String {
    val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
    return "\"$escaped\""
}

package com.screamingyellowfish.media.applet.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Profiling counters, histogram ranks, the single UI probe, and the bounded log.
 * The clock and the writer gate are controlled by the test. Nothing sleeps and nothing is fetched.
 */
class ProfileSessionTest {
    /**
     * A disabled flag does not count, and an enabled request does.
     *
     * @throws AssertionError when the flag does not follow SYF_PROFILE or syf.profile.
     */
    @Test
    fun profileFlagFollowsTheEnvironmentAndProperty() {
        assertFalse(profileRequested(null, null))
        assertFalse(profileRequested("0", null))
        assertTrue(profileRequested("1", null))
        assertTrue(profileRequested("true", null))
        assertTrue(profileRequested(null, "true"))
    }

    /**
     * Percentiles use the bucket upper edge after the counts are combined.
     * Averaging two percentile numbers is not the same rank.
     *
     * @throws AssertionError when the merged rank is the average of the separate medians.
     */
    @Test
    fun histogramPercentileUsesMergedBucketCounts() {
        val first = DelayHistogram()
        first.add(10)
        val second = DelayHistogram()
        repeat(99) { second.add(1_000) }
        val merged = LongArray(PROFILE_BUCKET_MS.size)
        val a = first.copyCounts()
        val b = second.copyCounts()
        for (i in merged.indices) {
            merged[i] = a[i] + b[i]
        }
        val combined = DelayHistogram()
        combined.add(10)
        repeat(99) { combined.add(1_000) }
        assertEquals(100, combined.total)
        assertEquals(1_000L, combined.percentile(0.50))
        assertEquals(combined.percentile(0.50), percentileOf(merged, 0.50))
        assertEquals(1_000L, combined.max)
        assertEquals(99L, combined.over250)
    }

    /**
     * A second probe is refused until the first one completes.
     *
     * @throws AssertionError when two probes are outstanding or the measured delay is wrong.
     */
    @Test
    fun onlyOneUiProbeIsOutstanding() {
        val gate = ProbeGate()
        assertTrue(gate.tryAcquire(1_000_000_000L))
        assertFalse(gate.tryAcquire(2_000_000_000L))
        assertEquals(1_000L, gate.ageMs(2_000_000_000L))
        assertEquals(1_000L, gate.complete(2_000_000_000L))
        assertNull(gate.ageMs(3_000_000_000L))
        assertTrue(gate.tryAcquire(3_000_000_000L))
    }

    /**
     * HTTP retries stay out of the repeated-call count, and a later non-retry does not.
     * The identity map stops accepting new labels at its cap.
     *
     * @throws AssertionError when a retry is counted as a new cycle or the cap is ignored.
     */
    @Test
    fun logoCountersSeparateRetriesFromANewCycle() {
        val logos = LogoCounters()
        logos.http(retry = false, identity = 7)
        logos.http(retry = true, identity = 7)
        logos.http(retry = false, identity = 7)
        logos.httpDone()
        logos.httpDone()
        logos.httpDone()
        assertEquals(3L, logos.httpStarted.get())
        assertEquals(3L, logos.httpCompleted.get())
        assertEquals(1L, logos.repeatedHttp.get())
        logos.decode(ok = true, elapsedNs = 2_000_000L, identity = null)
        logos.noteDecodeIdentity(7)
        logos.noteDecodeIdentity(7)
        assertEquals(1L, logos.decodeAttempts.get())
        assertEquals(1L, logos.repeatedDecodes.get())
        logos.jobFinished(true, 40)
        logos.jobFinished(false, -1)
        assertEquals(1L, logos.jobsSucceeded.get())
        assertEquals(1L, logos.jobsFailed.get())
        assertEquals(1L, logos.jobDurations.total)
        val overflow = LogoCounters()
        repeat(IDENTITY_CAP + 2) { overflow.http(retry = false, identity = it) }
        assertEquals(2L, overflow.identityOverflow.get())
    }

    /**
     * A log keeps one unpublished line, writes that line, and stops without waiting on a clock.
     *
     * @throws AssertionError when more than one line is kept or the final line is missing.
     */
    @Test
    fun profileLogKeepsOnePendingLineAndStops() {
        val dir = Files.createTempDirectory("syf-profile")
        val path = dir.resolve("profile-applet-test.jsonl")
        val hold = CountDownLatch(1)
        val log = ProfileLog(path, hold)
        assertTrue(log.parked.await(2, TimeUnit.SECONDS))
        log.publish("{\"kind\":\"sample\",\"n\":1}")
        log.publish("{\"kind\":\"sample\",\"n\":2}")
        log.publish("{\"kind\":\"final\",\"n\":3}")
        assertEquals(2L, log.dropped.get())
        hold.countDown()
        assertTrue(log.stop(2_000))
        val text = Files.readString(path).trim()
        assertEquals("{\"kind\":\"final\",\"n\":3}", text)
    }

    /** Rank in a bucket array using the same ceiling rule as [DelayHistogram]. */
    private fun percentileOf(counts: LongArray, quantile: Double): Long {
        val total = counts.sum()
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
}

package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cable test: it must exercise the link without ever writing to the phone. */
class FastbootLinkTest {

    private fun client(device: FakeFastbootDevice) =
        FastbootClient(device, FastbootClient.Config(commandTimeoutMs = 50, longCommandTimeoutMs = 50, writeTimeoutMs = 50))

    /** A clock that advances exactly [stepMs] every time it is read, so durations are exact. */
    private fun steppingClock(stepMs: Long): () -> Long {
        var t = 0L
        return { t += stepMs * 1_000_000L; t }
    }

    @Test fun aPassingTestSendsOnlyDownloadsAndNothingThatWritesStorage() {
        val device = FakeFastbootDevice()
        val result = client(device).linkTest(totalBytes = 1_000_000, roundBytes = 250_000)
        assertTrue(result.toString(), result.passed)
        assertEquals(4, result.rounds.size)
        assertEquals(1_000_000L, result.totalBytes)
        assertNull(result.failure)
        assertFalse(result.needsReconnect)
        assertEquals("one download command per round and nothing else", List(4) { "download:%08x".format(250_000) }, device.commands)
        assertTrue("no flash, erase, create, delete, resize, unlock or slot change", device.flashLog.isEmpty() && device.flashed.isEmpty())
        assertTrue(device.commands.none { !it.startsWith("download:") })
    }

    @Test fun theLastRoundIsShorterWhenTheTotalIsNotAMultipleOfTheRound() {
        val device = FakeFastbootDevice()
        val result = client(device).linkTest(totalBytes = 2_500_000, roundBytes = 1_000_000)
        assertTrue(result.passed)
        assertEquals(listOf(1_000_000L, 1_000_000L, 500_000L), result.rounds.map { it.bytes })
    }

    @Test fun speedsComeFromTheClockAndTheSlowestRoundIsReported() {
        val device = FakeFastbootDevice()
        // Each round reads the clock twice (start, end). Make round 1 take 1000 ms and round 2 take 2000 ms.
        val ticks = ArrayDeque(listOf(0L, 1_000_000_000L, 1_000_000_000L, 3_000_000_000L))
        val result = client(device).linkTest(2_000_000, 1_000_000, nanoClock = { ticks.removeFirst() })
        assertTrue(result.passed)
        assertEquals(listOf(1000L, 2000L), result.rounds.map { it.millis })
        assertEquals("2 MB in 3 s", 2.0 / 3.0, result.averageMbPerSecond!!, 1e-9)
        assertEquals("slowest round moved 1 MB in 2 s", 0.5, result.slowestMbPerSecond!!, 1e-9)
    }

    @Test fun progressRunsFromZeroToTheTotalAcrossRounds() {
        val device = FakeFastbootDevice()
        val seen = ArrayList<Pair<Long, Long>>()
        val result = client(device).linkTest(100_000, 40_000, listener = { done, total -> seen += done to total }, nanoClock = steppingClock(1))
        assertTrue(result.passed)
        assertTrue(seen.all { it.second == 100_000L })
        assertEquals("never goes backwards", seen.map { it.first }, seen.map { it.first }.sorted())
        assertEquals(100_000L, seen.last().first)
    }

    @Test fun aPhoneThatStopsAnsweringIsReportedAsAFailureNeedingAReconnectAndNothingIsWritten() {
        val device = FakeFastbootDevice().apply { silentForCommandPrefix = "download:" }
        val result = client(device).linkTest(1_000_000, 250_000)
        assertFalse(result.passed)
        assertNotNull(result.failure)
        assertTrue(result.failure!!, result.failure!!.contains("USB transfer failed"))
        assertTrue(result.needsReconnect)
        assertTrue(device.flashLog.isEmpty())
    }

    @Test fun aPhoneThatLeavesTheBusDuringTheTestIsAFailure() {
        val device = FakeFastbootDevice().apply { disconnectOnCommandPrefix = "download:" }
        val result = client(device).linkTest(1_000_000, 250_000)
        assertFalse(result.passed)
        assertTrue(result.needsReconnect)
        assertTrue(result.rounds.isEmpty())
    }

    @Test fun aPhoneThatAnswersWithTheWrongLengthIsAProtocolFailure() {
        val device = FakeFastbootDevice().apply { dataLengthOverride = 5 }
        val result = client(device).linkTest(1_000_000, 250_000)
        assertFalse(result.passed)
        assertTrue(result.failure!!, result.failure!!.contains("Unexpected reply"))
        assertTrue(result.needsReconnect)
    }

    @Test fun cancellingBetweenRoundsStopsCleanlyWithoutNeedingAReconnect() {
        val device = FakeFastbootDevice()
        // One 16 KiB chunk per round: calls alternate (round check, chunk check). Cancel on the third call = start of round 2.
        var calls = 0
        val result = client(device).linkTest(32_768, 16_384, cancel = { ++calls >= 3 })
        assertTrue(result.cancelled)
        assertFalse(result.passed)
        assertEquals(1, result.rounds.size)
        assertFalse("the phone is idle between rounds", result.needsReconnect)
    }

    @Test fun cancellingInTheMiddleOfARoundLeavesThePhoneMidTransferSoItNeedsAReconnect() {
        val device = FakeFastbootDevice()
        var calls = 0
        val result = client(device).linkTest(1_000_000, 500_000, cancel = { ++calls >= 2 })
        assertTrue(result.cancelled)
        assertTrue(result.needsReconnect)
        assertTrue(device.flashLog.isEmpty())
    }

    @Test fun badArgumentsAreRejectedBeforeAnythingIsSent() {
        val device = FakeFastbootDevice()
        for ((total, round) in listOf(0L to 4096L, 1000L to 10L)) {
            try {
                client(device).linkTest(total, round)
                org.junit.Assert.fail("expected IllegalArgumentException for $total/$round")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertTrue(device.commands.isEmpty())
    }

    @Test fun theTestBytesAreExactlyTheRequestedLengthDeterministicAndNotConstant() {
        // A stuck data line would go unnoticed if the test sent zeros, so the pattern must vary, and it must be repeatable.
        fun run(): List<ByteArray> {
            val device = FakeFastbootDevice()
            assertTrue(client(device).linkTest(20_000, 12_000).passed)
            return device.downloads
        }
        val a = run()
        val b = run()
        assertEquals(listOf(12_000, 8_000), a.map { it.size })
        assertTrue(a.indices.all { a[it].contentEquals(b[it]) })
        assertTrue("not constant", a[0].toSet().size > 100)
    }
}

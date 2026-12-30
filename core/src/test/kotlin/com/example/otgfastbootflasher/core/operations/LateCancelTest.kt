package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.firmware.AndroidSparse
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FilterInputStream
import java.io.IOException

/** A Cancel that arrives while the LAST (or only) chunk is being sent must still stop the flash command. */
class LateCancelTest {
    private fun cancelledOnceDataIsOnTheWire(imageBytes: Int) {
        val device = FakeFastbootDevice()
        val rig = Fixtures.rig(device)
        val profile = Fixtures.profile()
        val pkg = Fixtures.pkg(listOf(Fixtures.image("boot.img", size = imageBytes)))
        val plan = Fixtures.flashPlan(pkg)
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verify(rig, profile), pkg, Fixtures.approvalsFor(plan))
        val report = rig.engine.execute(ctx, CancelSignal { device.downloadWriteLengths.isNotEmpty() })
        assertEquals(report.outcomes.toString(), OverallStatus.CANCELLED, report.overall)
        assertTrue(report.requiresReconnect)
        assertTrue(device.flashed.isEmpty())
        assertTrue(device.commands.none { it.startsWith("flash:") })
    }

    @Test fun imageThatFitsInOneChunk() = cancelledOnceDataIsOnTheWire(100_000)

    @Test fun skipFullyFallsBackToReadingWhenTheStreamCannotSeek() {
        val unseekable = object : FilterInputStream(ByteArray(1000).inputStream()) {
            override fun skip(n: Long): Long = throw IOException("Illegal seek")
        }
        AndroidSparse.skipFully(unseekable, 999)
        assertEquals(0, unseekable.read())
        assertEquals(-1, unseekable.read())
    }
}

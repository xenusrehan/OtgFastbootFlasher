package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.safety.Approvals
import com.example.otgfastbootflasher.core.safety.ViolationCode
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pause and resume: a plan that stopped on a repeatable step can be continued at that step, never from the start, and
 * never without every normal check passing again.
 */
class ResumeTest {

    private val parts = listOf("boot", "vendor_boot", "dtbo")
    private val profile = Fixtures.profile(flash = parts.joinToString(", "))
    private val pkg = Fixtures.pkg(parts.mapIndexed { i, p -> Fixtures.image("$p.img", 4096, i + 3) })

    private fun plan(): OperationPlan = OperationPlan.create(
        parts.map { p -> val img = pkg.image("$p.img")!!; OperationStep.Flash(p, "$p.img", img.size, img.sha256!!) },
        profile.id, pkg.label,
    )

    private fun ctx(rig: Fixtures.Rig, plan: OperationPlan) =
        Fixtures.ctx(plan, profile, Fixtures.verify(rig, profile), pkg, Fixtures.approvalsFor(plan, parts.toSet()))

    private fun flashesOf(device: FakeFastbootDevice, part: String) = device.commands.count { it == "flash:$part" }

    @Test fun aDeviceFailureOnAFlashCanBeResumedOnTheSameConnectionAndEarlierStepsAreNotRepeated() {
        val device = FakeFastbootDevice().apply { failFlashFromCount = 1 }
        val rig = Fixtures.rig(device)
        val plan = plan()
        val first = rig.engine.execute(ctx(rig, plan), CancelSignal.NEVER)
        assertEquals(OverallStatus.FAILED, first.overall)
        val point = first.resume
        assertNotNull(first.toString(), point)
        assertEquals(1, point!!.nextIndex)
        assertEquals(plan.hash, point.planHash)
        assertFalse("the phone answered FAIL properly, so the link is clean", point.requiresNewSession)
        assertTrue(first.outcomes[1].retryable)
        assertEquals(1, flashesOf(device, "boot"))

        device.failFlashFromCount = -1 // the cable was changed / the cause went away
        rig.engine.reset()
        val second = rig.engine.execute(ctx(rig, plan), CancelSignal.NEVER, resume = point)
        assertEquals(second.outcomes.toString(), OverallStatus.SUCCEEDED, second.overall)
        assertEquals(3, second.outcomes.size)
        assertNull(second.resume)
        assertEquals("step 1 must not be sent again", 1, flashesOf(device, "boot"))
        assertEquals(1, device.flashLog.count { it.first == "vendor_boot" })
        assertEquals(1, device.flashLog.count { it.first == "dtbo" })
    }

    @Test fun aDropDuringAStepNeedsANewUsbSessionAndThenResumesOnAFreshConnection() {
        val dev1 = FakeFastbootDevice().apply { dropAfterFlashNumber = 0 }
        val rig1 = Fixtures.rig(dev1)
        val plan = plan()
        val ctx1 = ctx(rig1, plan) // verified while the phone was still there
        val first = rig1.engine.execute(ctx1, CancelSignal.NEVER)
        val point = first.resume
        assertNotNull(first.toString(), point)
        assertEquals("the first step's result could not be confirmed, so it is repeated", 0, point!!.nextIndex)
        assertTrue(point.requiresNewSession)

        // Same USB session: refused before anything is sent, and the point stays resumable.
        rig1.engine.reset()
        val sameSession = rig1.engine.execute(ctx1, CancelSignal.NEVER, resume = point)
        assertEquals(OverallStatus.BLOCKED, sameSession.overall)
        assertTrue(sameSession.outcomes.first { it.status == StepStatus.BLOCKED }.message.contains("re-plug"))
        assertNotNull(sameSession.resume)

        // The cable was re-plugged: new session, same phone (same serial), verified again.
        val dev2 = FakeFastbootDevice().apply { sessionId = 2 }
        val rig2 = Fixtures.rig(dev2)
        val resumed = rig2.engine.execute(ctx(rig2, plan), CancelSignal.NEVER, resume = point)
        assertEquals(resumed.outcomes.toString(), OverallStatus.SUCCEEDED, resumed.overall)
        assertEquals(parts, dev2.flashLog.map { it.first })
    }

    @Test fun resumingOnADifferentPhoneIsRefusedAndNothingIsSent() {
        val dev1 = FakeFastbootDevice().apply { dropAfterFlashNumber = 0 }
        val rig1 = Fixtures.rig(dev1)
        val plan = plan()
        val point = rig1.engine.execute(ctx(rig1, plan), CancelSignal.NEVER).resume!!

        val other = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("serialno" to "SOMEONE-ELSES-PHONE")).apply { sessionId = 2 }
        val rig2 = Fixtures.rig(other)
        val report = rig2.engine.execute(ctx(rig2, plan), CancelSignal.NEVER, resume = point)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(report.outcomes.first { it.status == StepStatus.BLOCKED }.message.contains("different phone"))
        assertTrue(other.destructiveCommands.isEmpty())
    }

    @Test fun resumingInAnotherModeIsRefused() {
        val dev1 = FakeFastbootDevice().apply { dropAfterFlashNumber = 0 }
        val rig1 = Fixtures.rig(dev1)
        val plan = plan()
        val point = rig1.engine.execute(ctx(rig1, plan), CancelSignal.NEVER).resume!!
        assertEquals(DeviceMode.FASTBOOT_BOOTLOADER, point.mode)

        val userspace = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("is-userspace" to "yes")).apply { sessionId = 2 }
        val rig2 = Fixtures.rig(userspace)
        val report = rig2.engine.execute(ctx(rig2, plan), CancelSignal.NEVER, resume = point)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(userspace.destructiveCommands.isEmpty())
    }

    @Test fun aResumePointFromAnotherPlanIsRefusedAndIsNotResumable() {
        val device = FakeFastbootDevice().apply { failFlashFromCount = 1 }
        val rig = Fixtures.rig(device)
        val point = rig.engine.execute(ctx(rig, plan()), CancelSignal.NEVER).resume!!

        val other = OperationPlan.create(listOf(plan().steps.first()), profile.id, pkg.label)
        device.failFlashFromCount = -1
        rig.engine.reset()
        val report = rig.engine.execute(ctx(rig, other), CancelSignal.NEVER, resume = point)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertNull("a different plan cannot be continued", report.resume)
        assertEquals("only the first plan's first step was ever sent", 1, device.flashLog.size)
    }

    @Test fun aTamperedRecordOfFinishedStepsIsRefused() {
        val device = FakeFastbootDevice().apply { failFlashFromCount = 1 }
        val rig = Fixtures.rig(device)
        val plan = plan()
        val point = rig.engine.execute(ctx(rig, plan), CancelSignal.NEVER).resume!!
        device.failFlashFromCount = -1
        for (bad in listOf(point.copy(priorOutcomes = emptyList()), point.copy(nextIndex = 2), point.copy(nextIndex = 9))) {
            rig.engine.reset()
            val report = rig.engine.execute(ctx(rig, plan), CancelSignal.NEVER, resume = bad)
            assertEquals(OverallStatus.BLOCKED, report.overall)
        }
        assertEquals("nothing further was sent", 1, device.flashLog.size)
    }

    @Test fun aStepTheSafetyPolicyRefusedIsNeverResumable() {
        val device = FakeFastbootDevice()
        val rig = Fixtures.rig(device)
        val plan = plan()
        val noApproval = Fixtures.ctx(plan, profile, Fixtures.verify(rig, profile), pkg, Approvals(confirmedPlanHash = plan.hash))
        val report = rig.engine.execute(noApproval, CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertNull(report.resume)
        assertFalse(report.outcomes.any { it.retryable })
        assertTrue(device.destructiveCommands.isEmpty())
    }

    @Test fun rebootAndUnlockStepsAreNeverOfferedForRetry() {
        val device = FakeFastbootDevice().apply { failReboot = "no" }
        val rig = Fixtures.rig(device)
        val p = OperationPlan.create(
            listOf(plan().steps.first(), OperationStep.Reboot(RebootTarget.NORMAL)), profile.id, pkg.label,
        )
        val report = rig.engine.execute(Fixtures.ctx(p, profile, Fixtures.verify(rig, profile), pkg, Fixtures.approvalsFor(p, setOf("boot"))), CancelSignal.NEVER)
        assertEquals(StepStatus.FAILED, report.outcomes.last().status)
        assertFalse(report.outcomes.last().retryable)
        assertNull(report.resume)
    }

    @Test fun cancellingBeforeAStepIsAPauseThatCanBeResumed() {
        val device = FakeFastbootDevice()
        val rig = Fixtures.rig(device)
        val plan = plan()
        val cancelAfterFirst = CancelSignal { device.flashLog.isNotEmpty() }
        val first = rig.engine.execute(ctx(rig, plan), cancelAfterFirst)
        assertEquals(OverallStatus.CANCELLED, first.overall)
        val point = first.resume
        assertNotNull(point)
        assertEquals(1, point!!.nextIndex)
        assertFalse("nothing was in flight, so the same connection is fine", point.requiresNewSession)

        rig.engine.reset()
        val second = rig.engine.execute(ctx(rig, plan), CancelSignal.NEVER, resume = point)
        assertEquals(OverallStatus.SUCCEEDED, second.overall)
        assertEquals(parts, device.flashLog.map { it.first })
    }

    @Test fun resumingStillAsksThePolicyAboutEveryRemainingStep() {
        // The resumed run must not skip any check: without approvals the remaining step is refused exactly like in a fresh run.
        val device = FakeFastbootDevice().apply { failFlashFromCount = 1 }
        val rig = Fixtures.rig(device)
        val plan = plan()
        val point = rig.engine.execute(ctx(rig, plan), CancelSignal.NEVER).resume!!
        device.failFlashFromCount = -1
        rig.engine.reset()
        val bare = Fixtures.ctx(plan, profile, Fixtures.verify(rig, profile), pkg, Approvals(confirmedPlanHash = plan.hash))
        val report = rig.engine.execute(bare, CancelSignal.NEVER, resume = point)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(report.outcomes[1].violations.any { it.code == ViolationCode.MANUAL_CONFIRMATION_REQUIRED })
        assertEquals(1, device.flashLog.size)
    }

    // ------------------------------------------------------------------ logical partitions

    private fun fastbootd(extra: Map<String, String> = emptyMap()) =
        FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("is-userspace" to "yes") + extra)

    private val logicalProfile = Fixtures.profile(flash = "system_a, system", products = Fixtures.PRODUCT)
    private val sysImg = Fixtures.image("system.img", 8192, 5)
    private val sysPkg = Fixtures.pkg(listOf(sysImg))

    private fun logicalPlan(): OperationPlan = OperationPlan.create(
        listOf(
            OperationStep.DeleteLogicalPartition("system_a"),
            OperationStep.CreateLogicalPartition("system_a", 8192),
            OperationStep.Flash("system_a", "system.img", 8192, sysPkg.image("system.img")!!.sha256!!),
        ),
        logicalProfile.id, sysPkg.label,
    )

    private fun resumeAtCreate(plan: OperationPlan, device: FakeFastbootDevice) = ResumePoint(
        planHash = plan.hash, nextIndex = 1,
        priorOutcomes = listOf(StepOutcome(plan.steps[0], StepStatus.SUCCEEDED, "ok")),
        failedSessionId = device.sessionId, requiresNewSession = false,
        serial = FakeFastbootDevice.DEFAULT_VARS["serialno"], mode = DeviceMode.FASTBOOTD, reason = "test",
    )

    @Test fun aRepeatedCreateStepRecognisesThatItAlreadyWorkedAndDoesNotSendItAgain() {
        val device = fastbootd(mapOf("partition-size:system_a" to "0x2000")).apply { logicalPartitions["system_a"] = 8192L; sessionId = 2 }
        val rig = Fixtures.rig(device)
        val plan = logicalPlan()
        val ctx = Fixtures.ctx(plan, logicalProfile, Fixtures.verify(rig, logicalProfile), sysPkg, Fixtures.approvalsFor(plan, setOf("system_a")))
        val report = rig.engine.execute(ctx, CancelSignal.NEVER, resume = resumeAtCreate(plan, device))
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
        assertTrue(report.outcomes[1].message.contains("already exists at the exact size"))
        assertTrue("create-logical-partition must not be sent again", device.commands.none { it.startsWith("create-logical-partition") })
        assertEquals(1, device.flashLog.size)
    }

    @Test fun aRepeatedCreateStepWithAnUnexpectedSizeIsNotTreatedAsDone() {
        val device = fastbootd(mapOf("partition-size:system_a" to "0x1000")).apply { logicalPartitions["system_a"] = 4096L; sessionId = 2 }
        val rig = Fixtures.rig(device)
        val plan = logicalPlan()
        val ctx = Fixtures.ctx(plan, logicalProfile, Fixtures.verify(rig, logicalProfile), sysPkg, Fixtures.approvalsFor(plan, setOf("system_a")))
        val report = rig.engine.execute(ctx, CancelSignal.NEVER, resume = resumeAtCreate(plan, device))
        assertTrue("a partition of the wrong size must not be accepted", report.overall != OverallStatus.SUCCEEDED)
        assertTrue(device.flashLog.isEmpty())
    }
}

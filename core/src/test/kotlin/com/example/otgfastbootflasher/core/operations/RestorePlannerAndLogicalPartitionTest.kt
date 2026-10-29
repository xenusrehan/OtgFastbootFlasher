package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfileParser
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.safety.Approvals
import com.example.otgfastbootflasher.core.safety.LiveState
import com.example.otgfastbootflasher.core.safety.SafetyConfig
import com.example.otgfastbootflasher.core.safety.SafetyDecision
import com.example.otgfastbootflasher.core.safety.SafetyPolicy
import com.example.otgfastbootflasher.core.safety.ViolationCode
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import com.example.otgfastbootflasher.core.testing.MemoryImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RestorePlannerAndLogicalPartitionTest {

    private fun nord4Profile() = DeviceProfileParser.parse(findProfilesDir().resolve("oneplus-nord-4-cph2661.profile").readText())

    private fun findProfilesDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            File(dir, "profiles").takeIf { it.isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        error("profiles/ directory not found above ${System.getProperty("user.dir")}")
    }

    @Test fun restorePlannerAutoSelectsEitherSlotAOrSlotBDependingOnDeviceCurrentSlot() {
        val profile = nord4Profile()
        val images = listOf(
            Fixtures.image("boot.img", 4096, 1),
            Fixtures.image("init_boot.img", 4096, 2),
            Fixtures.image("vendor_boot.img", 4096, 3),
            Fixtures.image("dtbo.img", 4096, 4),
            Fixtures.image("recovery.img", 4096, 5),
            Fixtures.image("vbmeta.img", 4096, 6),
            Fixtures.image("system.img", 8192, 7),
            Fixtures.image("vendor.img", 8192, 8),
            Fixtures.image("my_stock.img", 8192, 9),
            Fixtures.image("modem.img", 4096, 10),
            Fixtures.image("abl.img", 4096, 11),
            Fixtures.image("xbl.img", 4096, 12),
        )
        val pkg = Fixtures.pkg(images)

        for ((rawSlot, expectedSlot) in listOf("a" to "a", "_a" to "a", "A" to "a", "b" to "b", "_b" to "b", "slot_b" to "b")) {
            val s = expectedSlot
            val bundle = RestorePlanner.build(pkg, profile, currentSlot = rawSlot, rebootAfterPhase2 = true, phase2RebootTarget = RebootTarget.RECOVERY)
            assertTrue(bundle.blockingProblems.toString(), bundle.isReady)
            assertEquals(s, bundle.activeSlot)
            assertEquals(setOf("modem", "abl", "xbl"), bundle.skippedImages.map { it.basePartition }.toSet())
            assertEquals(
                listOf("vbmeta_$s", "dtbo_$s", "boot_$s", "init_boot_$s", "vendor_boot_$s", "recovery_$s"),
                bundle.bootItems.map { it.targetPartition },
            )
            assertTrue(bundle.phase1Plan.isExecutable)
            assertEquals(OperationStep.Reboot(RebootTarget.FASTBOOTD), bundle.phase1Plan.steps.last())

            assertEquals(listOf("system_$s", "vendor_$s", "my_stock_$s"), bundle.logicalItems.map { it.targetPartition })
            assertTrue(bundle.phase2Plan.problems.toString(), bundle.phase2Plan.isExecutable)
            val p2 = bundle.phase2Plan.steps
            assertEquals(
                listOf(
                    OperationStep.DeleteLogicalPartition("system_$s"),
                    OperationStep.DeleteLogicalPartition("vendor_$s"),
                    OperationStep.DeleteLogicalPartition("my_stock_$s"),
                    OperationStep.CreateLogicalPartition("system_$s", 8192),
                    OperationStep.CreateLogicalPartition("vendor_$s", 8192),
                    OperationStep.CreateLogicalPartition("my_stock_$s", 8192),
                ),
                p2.take(6),
            )
            assertEquals(listOf("system_$s", "vendor_$s", "my_stock_$s"), p2.drop(6).filterIsInstance<OperationStep.Flash>().map { it.partition })
            assertEquals(OperationStep.Reboot(RebootTarget.RECOVERY), p2.last())
        }
    }

    @Test fun nord4ProfileAllowsOdmDlkmAndTheRestorePlannerFlashesItBothSlots() {
        val profile = nord4Profile()
        assertTrue(profile.flashAllowlist.containsAll(listOf("odm_dlkm", "odm_dlkm_a", "odm_dlkm_b")))
        val pkg = Fixtures.pkg(
            listOf(
                Fixtures.image("boot.img", 4096, 1),
                Fixtures.image("odm.img", 8192, 2),
                Fixtures.image("odm_dlkm.img", 4096, 3),
                Fixtures.image("system.img", 8192, 4),
                Fixtures.image("modem.img", 4096, 5),
            ),
        )
        for (slot in listOf("a", "b")) {
            val bundle = RestorePlanner.build(pkg, profile, currentSlot = slot)
            assertTrue(bundle.blockingProblems.toString(), bundle.isReady)
            // odm_dlkm is a logical partition: it must be in phase 2 (FastbootD), after odm, never skipped.
            assertEquals(listOf("system_$slot", "odm_$slot", "odm_dlkm_$slot"), bundle.logicalItems.map { it.targetPartition })
            assertEquals(setOf("modem"), bundle.skippedImages.map { it.basePartition }.toSet())
            assertTrue(bundle.phase2Plan.problems.toString(), bundle.phase2Plan.isExecutable)
            assertTrue(bundle.phase2Plan.steps.contains(OperationStep.CreateLogicalPartition("odm_dlkm_$slot", 4096)))
        }
    }

    @Test fun restorePlannerRefusesWhenActiveSlotIsMissingOrUnknown() {
        val profile = nord4Profile()
        val pkg = Fixtures.pkg(listOf(Fixtures.image("boot.img"), Fixtures.image("system.img")))
        val bundle = RestorePlanner.build(pkg, profile, currentSlot = null)
        assertFalse(bundle.isReady)
        assertTrue(bundle.blockingProblems.any { it.contains("current-slot") })
    }

    @Test fun endToEndTwoPhaseRestoreFlashesBootThenRebootsToFastbootdThenRecreatesAndFlashesLogicalPartitionsOnEitherSlot() {
        val profile = nord4Profile()
        val bootImg = MemoryImage("boot.img", ByteArray(4096) { (it + 3).toByte() })
        val recoveryImg = MemoryImage("recovery.img", ByteArray(4096) { (it + 5).toByte() })
        val sysImg = MemoryImage("system.img", ByteArray(8192) { (it + 7).toByte() })
        val myStockImg = MemoryImage("my_stock.img", ByteArray(8192) { (it + 9).toByte() })
        val modemImg = MemoryImage("modem.img", ByteArray(4096) { 0x55 })
        val pkg = Fixtures.pkg(listOf(bootImg, recoveryImg, sysImg, myStockImg, modemImg))

        for (slot in listOf("a", "b")) {
            val bundle = RestorePlanner.build(pkg, profile, currentSlot = slot, rebootAfterPhase2 = false)
            assertTrue(bundle.isReady)

            val bootloaderDevice = FakeFastbootDevice(
                FakeFastbootDevice.DEFAULT_VARS + mapOf("product" to "pineapple", "variant" to "CPH2661", "current-slot" to slot, "unlocked" to "yes"),
            )
            val rig1 = Fixtures.rig(bootloaderDevice)
            val verified1 = Fixtures.verify(rig1, profile)
            val approvals1 = Approvals(
                confirmedPlanHash = bundle.phase1Plan.hash,
                manualTargetProduct = "pineapple",
                manualPartitions = bundle.phase1Plan.touchedFlashPartitions,
            )
            val report1 = rig1.engine.execute(Fixtures.ctx(bundle.phase1Plan, profile, verified1, pkg, approvals1), CancelSignal.NEVER)
            assertEquals(report1.outcomes.toString(), OverallStatus.SUCCEEDED, report1.overall)
            assertTrue(report1.requiresReconnect)
            assertArrayEquals(bootImg.bytes, bootloaderDevice.flashed["boot_$slot"])
            assertArrayEquals(recoveryImg.bytes, bootloaderDevice.flashed["recovery_$slot"])
            assertTrue(bootloaderDevice.commands.contains("reboot-fastboot"))

            val fastbootdDevice = FakeFastbootDevice(
                FakeFastbootDevice.DEFAULT_VARS + mapOf(
                    "product" to "pineapple",
                    "variant" to "CPH2661",
                    "current-slot" to slot,
                    "is-userspace" to "yes",
                    "unlocked" to "yes",
                ),
            ).apply {
                sessionId = 2
                logicalPartitions["system_$slot"] = 16384L
                failDeleteWhenMissingLogicalPartition = true
            }
            val rig2 = Fixtures.rig(fastbootdDevice)
            val verified2 = Fixtures.verify(rig2, profile)
            val approvals2 = Approvals(
                confirmedPlanHash = bundle.phase2Plan.hash,
                manualTargetProduct = "pineapple",
                manualPartitions = bundle.phase2Plan.touchedFlashPartitions,
            )
            val report2 = rig2.engine.execute(Fixtures.ctx(bundle.phase2Plan, profile, verified2, pkg, approvals2), CancelSignal.NEVER)
            assertEquals(report2.outcomes.toString(), OverallStatus.SUCCEEDED, report2.overall)
            assertEquals(mapOf("system_$slot" to 8192L, "my_stock_$slot" to 8192L), fastbootdDevice.logicalPartitions)
            assertArrayEquals(sysImg.bytes, fastbootdDevice.flashed["system_$slot"])
            assertArrayEquals(myStockImg.bytes, fastbootdDevice.flashed["my_stock_$slot"])
            assertFalse("critical modem partition must never be touched", fastbootdDevice.flashed.containsKey("modem") || fastbootdDevice.flashed.containsKey("modem_$slot"))
        }
    }

    @Test fun logicalPartitionStepsAndFlashesAreBlockedInBootloaderMode() {
        val profile = nord4Profile()
        val sysImg = MemoryImage("system.img", ByteArray(4096) { 1 })
        val pkg = Fixtures.pkg(listOf(sysImg))
        val bootloaderDevice = FakeFastbootDevice(
            FakeFastbootDevice.DEFAULT_VARS + mapOf("product" to "pineapple", "variant" to "CPH2661", "current-slot" to "b", "is-userspace" to "no"),
        )
        val rig = Fixtures.rig(bootloaderDevice)
        val verified = Fixtures.verify(rig, profile)

        val stepsToTest = listOf(
            OperationStep.DeleteLogicalPartition("system_b"),
            OperationStep.CreateLogicalPartition("system_b", 4096),
            OperationStep.ResizeLogicalPartition("system_b", 4096),
            OperationStep.Flash("system_b", "system.img", 4096, sysImg.bytes.let { Fixtures.sha(it) }),
        )
        for (step in stepsToTest) {
            val plan = OperationPlan.create(listOf(step), profile.id, pkg.label)
            val approvals = Approvals(plan.hash, manualTargetProduct = "pineapple", manualPartitions = setOf("system_b"))
            val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, approvals), CancelSignal.NEVER)
            assertEquals("Step $step must be blocked in bootloader mode", OverallStatus.BLOCKED, report.overall)
            assertTrue(report.outcomes.first().violations.any { it.code == ViolationCode.MODE_NOT_ALLOWED })
            rig.engine.reset()
        }
        assertTrue("nothing destructive may reach the phone in bootloader mode", bootloaderDevice.destructiveCommands.isEmpty())
    }

    @Test fun nonLogicalOrCriticalPartitionsCannotUseLogicalPartitionCommandsEvenInFastbootd() {
        val profile = nord4Profile()
        val fastbootdSnap = Fixtures.snapshot(product = "pineapple", variant = "CPH2661", mode = DeviceMode.FASTBOOTD, slot = "b")
        val verified = Fixtures.verifiedFor(profile, fastbootdSnap)
        val policy = SafetyPolicy.standard(SafetyConfig(requireTrustedChecksum = false))

        for (badPart in listOf("boot_b", "modem_b", "userdata")) {
            val step = OperationStep.DeleteLogicalPartition(badPart)
            val plan = OperationPlan.create(listOf(step), profile.id, null)
            val approvals = Approvals(plan.hash, manualTargetProduct = "pineapple", manualPartitions = setOf(badPart))
            val decision = policy.evaluate(step, Fixtures.ctx(plan, profile, verified, null, approvals, ChecksumState.MATCHED), LiveState(fastbootdSnap, 1, true))
            assertTrue("Expected refusal for $badPart, got $decision", decision is SafetyDecision.Refused)
            val ref = decision as SafetyDecision.Refused
            assertTrue(ref.has(ViolationCode.PARTITION_NOT_ALLOWED) || ref.has(ViolationCode.PARTITION_CRITICAL))
        }
    }

    @Test fun planValidatorRejectsReversedLogicalPartitionStepOrdering() {
        val flash = OperationStep.Flash("system_b", "system.img", 4096, "a".repeat(64))
        val createAfterFlash = OperationPlan.create(
            listOf(flash, OperationStep.CreateLogicalPartition("system_b", 4096)),
            "oneplus-nord-4-cph2661",
            "ota.zip",
        )
        assertFalse(createAfterFlash.isExecutable)
        assertTrue(createAfterFlash.problems.any { it.contains("must be created before it is flashed") })

        val deleteAfterCreate = OperationPlan.create(
            listOf(OperationStep.CreateLogicalPartition("system_b", 4096), OperationStep.DeleteLogicalPartition("system_b"), flash),
            "oneplus-nord-4-cph2661",
            "ota.zip",
        )
        assertFalse(deleteAfterCreate.isExecutable)
        assertTrue(deleteAfterCreate.problems.any { it.contains("cannot be deleted after it is created") })
    }
}

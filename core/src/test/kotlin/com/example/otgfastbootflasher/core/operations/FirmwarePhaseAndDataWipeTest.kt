package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfileParser
import com.example.otgfastbootflasher.core.device.PartitionClasses
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.safety.Approvals
import com.example.otgfastbootflasher.core.safety.LiveState
import com.example.otgfastbootflasher.core.safety.SafetyDecision
import com.example.otgfastbootflasher.core.safety.SafetyPolicy
import com.example.otgfastbootflasher.core.safety.ViolationCode
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Phase 3 (radio firmware from the bootloader) and the optional "delete data" plan. */
class FirmwarePhaseAndDataWipeTest {

    private fun findProfilesDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            File(dir, "profiles").takeIf { it.isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        error("profiles/ directory not found")
    }

    private fun nord4() = DeviceProfileParser.parse(findProfilesDir().resolve("oneplus-nord-4-cph2661.profile").readText())

    private val nord4Vars = FakeFastbootDevice.DEFAULT_VARS + mapOf("product" to "pineapple", "variant" to "CPH2661", "unlocked" to "yes")

    private fun policyFor(step: OperationStep, mode: DeviceMode, profile: com.example.otgfastbootflasher.core.device.DeviceProfile = nord4(), approvals: (OperationPlan) -> Approvals): SafetyDecision {
        val plan = OperationPlan.create(listOf(step), profile.id, null)
        val snap = Fixtures.snapshot(product = "pineapple", variant = "CPH2661", mode = mode)
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verifiedFor(profile, snap), null, approvals(plan))
        return SafetyPolicy.standard().evaluate(step, ctx, LiveState(snap, snap.sessionId, true))
    }

    private fun codes(d: SafetyDecision) = (d as SafetyDecision.Refused).violations.map { it.code }

    // ------------------------------------------------------------------ classification

    @Test fun firmwareClassificationCoversTheRadioAndBootChainButNotUserDataOrOrdinaryImages() {
        for (p in listOf("modem_a", "modem_b", "dsp_a", "bluetooth_b", "abl_a", "xbl_b", "tz_a", "persist", "modemst1")) {
            assertTrue("$p is firmware", PartitionClasses.isFirmware(p))
        }
        for (p in listOf("userdata", "metadata", "boot_a", "vendor_boot_a", "system_a", "vendor_a", "recovery_a", "vbmeta_a")) {
            assertFalse("$p is not firmware", PartitionClasses.isFirmware(p))
        }
        assertTrue(PartitionClasses.isUserData("userdata"))
        assertTrue(PartitionClasses.isUserData("metadata"))
        assertFalse(PartitionClasses.isUserData("modem_a"))
    }

    // ------------------------------------------------------------------ planner

    private fun firmwarePackage() = Fixtures.pkg(
        listOf(
            Fixtures.image("boot.img", 4096, 1),
            Fixtures.image("system.img", 8192, 2),
            Fixtures.image("modem.img", 4096, 3),
            Fixtures.image("dsp.img", 4096, 4),
            Fixtures.image("bluetooth.img", 4096, 5),
            Fixtures.image("abl.img", 4096, 6),
            Fixtures.image("xbl.img", 4096, 7),
            Fixtures.image("tz.img", 4096, 8),
            Fixtures.image("hyp.img", 4096, 9),
            Fixtures.image("persist.img", 4096, 10),
            Fixtures.image("modemst1.img", 4096, 11),
        ),
    )

    @Test fun onlyRadioFirmwareThePhoneProfilePermitsIsPlannedForPhase3AndTheBootChainAndCalibrationAreSkipped() {
        for (slot in listOf("a", "b")) {
            val bundle = RestorePlanner.build(firmwarePackage(), nord4(), currentSlot = slot)
            assertTrue(bundle.blockingProblems.toString(), bundle.isReady)
            assertEquals(listOf("modem_$slot", "bluetooth_$slot", "dsp_$slot"), bundle.firmwareItems.map { it.targetPartition })
            assertEquals(
                setOf("abl", "xbl", "tz", "hyp", "persist", "modemst1"),
                bundle.skippedImages.map { it.basePartition }.toSet(),
            )
            assertTrue(bundle.skippedImages.all { it.reason.isNotBlank() })
            val steps = bundle.phase3Plan.steps
            assertEquals(listOf("modem_$slot", "bluetooth_$slot", "dsp_$slot"), steps.filterIsInstance<OperationStep.Flash>().map { it.partition })
            assertTrue(bundle.phase3Plan.problems.toString(), bundle.phase3Plan.isExecutable)
            // The other slot is never touched.
            val other = if (slot == "a") "b" else "a"
            assertTrue(steps.none { it is OperationStep.Flash && it.partition.endsWith("_$other") })
        }
    }

    @Test fun aProfileThatDoesNotPermitFirmwareGetsNoPhase3AtAll() {
        val profile = Fixtures.profile(flash = "boot_a, boot_b, system_a, system_b", products = "pineapple")
        val bundle = RestorePlanner.build(firmwarePackage(), profile, currentSlot = "a")
        assertTrue(bundle.firmwareItems.isEmpty())
        assertTrue(bundle.phase3Plan.steps.isEmpty())
        assertTrue(bundle.skippedImages.map { it.basePartition }.containsAll(listOf("modem", "dsp", "bluetooth", "abl")))
    }

    @Test fun aCriticalPartitionOnTheFlashAllowlistButNotPermittedIsStillSkipped() {
        // modem is critical: being on the flash allowlist alone must not be enough.
        val profile = Fixtures.profile(flash = "boot_a, modem_a, dsp_a", products = "pineapple")
        val bundle = RestorePlanner.build(firmwarePackage(), profile, currentSlot = "a")
        assertEquals(listOf("dsp_a"), bundle.firmwareItems.map { it.targetPartition })
        assertTrue(bundle.skippedImages.any { it.basePartition == "modem" })
    }

    // ------------------------------------------------------------------ policy: firmware only from the bootloader

    private fun flashStep(part: String) = OperationStep.Flash(part, "$part.img", 4096, "0".repeat(64))

    private fun flashPolicy(part: String, mode: DeviceMode): SafetyDecision {
        val pkg = Fixtures.pkg(listOf(Fixtures.image("$part.img", 4096, 3)))
        val img = pkg.image("$part.img")!!
        val step = OperationStep.Flash(part, "$part.img", img.size, img.sha256!!)
        val profile = nord4()
        val plan = OperationPlan.create(listOf(step), profile.id, pkg.label)
        val snap = Fixtures.snapshot(product = "pineapple", variant = "CPH2661", mode = mode)
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verifiedFor(profile, snap), pkg, Approvals(confirmedPlanHash = plan.hash, manualTargetProduct = "pineapple", manualPartitions = setOf(part)))
        return SafetyPolicy.standard().evaluate(step, ctx, LiveState(snap, snap.sessionId, true))
    }

    @Test fun firmwareFlashesAreAllowedInTheBootloaderAndRefusedInFastbootdAndRecovery() {
        for (part in listOf("modem_a", "dsp_a", "bluetooth_a")) {
            assertEquals("$part in bootloader", SafetyDecision.Allowed, flashPolicy(part, DeviceMode.FASTBOOT_BOOTLOADER))
            val refused = flashPolicy(part, DeviceMode.FASTBOOTD)
            assertTrue("$part in FastbootD: $refused", codes(refused).contains(ViolationCode.MODE_NOT_ALLOWED))
        }
        // Ordinary images are unaffected by the new rule.
        assertEquals(SafetyDecision.Allowed, flashPolicy("boot_a", DeviceMode.FASTBOOTD))
        assertEquals(SafetyDecision.Allowed, flashPolicy("boot_a", DeviceMode.FASTBOOT_BOOTLOADER))
    }

    @Test fun bootChainAndCalibrationFlashesStayRefusedEvenInTheBootloaderForAMatchingVerifiedPhone() {
        for (part in listOf("abl_a", "xbl_a", "tz_a", "hyp_a", "persist", "modemst1", "fsg")) {
            val d = flashPolicy(part, DeviceMode.FASTBOOT_BOOTLOADER)
            assertTrue("$part must be refused: $d", d is SafetyDecision.Refused)
        }
    }

    @Test fun endToEndPhase3FlashesTheRadioFirmwareFromTheBootloaderAndNothingElse() {
        val pkg = firmwarePackage()
        val profile = nord4()
        val bundle = RestorePlanner.build(pkg, profile, currentSlot = "a")
        val device = FakeFastbootDevice(nord4Vars)
        val rig = Fixtures.rig(device)
        val verified = Fixtures.verify(rig, profile)
        val plan = bundle.phase3Plan
        val approvals = Approvals(confirmedPlanHash = plan.hash, manualTargetProduct = "pineapple", manualPartitions = plan.touchedFlashPartitions)
        val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, approvals), CancelSignal.NEVER)
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
        assertEquals(setOf("modem_a", "bluetooth_a", "dsp_a"), device.flashed.keys)
        assertArrayEquals(pkg.image("modem.img")!!.source.open().use { it.readBytes() }, device.flashed["modem_a"])
        assertTrue(device.commands.none { it.startsWith("erase:") || it.startsWith("set_active:") || it == "flashing unlock" })
    }

    @Test fun phase3IsRefusedStepByStepWhenThePhoneIsInFastbootd() {
        val pkg = firmwarePackage()
        val profile = nord4()
        val plan = RestorePlanner.build(pkg, profile, currentSlot = "a").phase3Plan
        val device = FakeFastbootDevice(nord4Vars + mapOf("is-userspace" to "yes"))
        val rig = Fixtures.rig(device)
        val verified = Fixtures.verify(rig, profile)
        val approvals = Approvals(confirmedPlanHash = plan.hash, manualTargetProduct = "pineapple", manualPartitions = plan.touchedFlashPartitions)
        val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, approvals), CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(device.flashed.isEmpty())
        assertTrue(device.destructiveCommands.isEmpty())
    }

    // ------------------------------------------------------------------ data wipe

    @Test fun theDataWipePlanErasesUserdataThenMetadataAndOptionallyReboots() {
        val profile = nord4()
        assertEquals(listOf(OperationStep.Erase("userdata"), OperationStep.Erase("metadata")), RestorePlanner.buildDataWipe(profile).steps)
        val withReboot = RestorePlanner.buildDataWipe(profile, RebootTarget.NORMAL)
        assertEquals(OperationStep.Reboot(RebootTarget.NORMAL), withReboot.steps.last())
        assertEquals(3, withReboot.steps.size)
        assertTrue(withReboot.problems.toString(), withReboot.isExecutable)
    }

    private fun wipeApprovals(plan: OperationPlan, backup: Boolean, confirmErase: Boolean = true) = Approvals(
        confirmedPlanHash = plan.hash,
        eraseConfirmedPartitions = if (confirmErase) setOf("userdata", "metadata") else emptySet(),
        dataWipeBackupConfirmed = backup,
    )

    @Test fun wipingUserDataNeedsTheBackupConfirmationAndThePartitionConfirmation() {
        val step = OperationStep.Erase("userdata")
        for (mode in listOf(DeviceMode.FASTBOOT_BOOTLOADER, DeviceMode.FASTBOOTD)) {
            val noBackup = policyFor(step, mode) { wipeApprovals(it, backup = false) }
            assertTrue("$mode: $noBackup", codes(noBackup).contains(ViolationCode.DATA_WIPE_NOT_CONFIRMED))
            val noErase = policyFor(step, mode) { wipeApprovals(it, backup = true, confirmErase = false) }
            assertTrue("$mode: $noErase", codes(noErase).contains(ViolationCode.ERASE_NOT_CONFIRMED))
            assertEquals(mode.toString(), SafetyDecision.Allowed, policyFor(step, mode) { wipeApprovals(it, backup = true) })
            assertEquals(mode.toString(), SafetyDecision.Allowed, policyFor(OperationStep.Erase("metadata"), mode) { wipeApprovals(it, backup = true) })
        }
    }

    @Test fun aProfileThatDoesNotListUserdataRefusesTheWipeEvenWithEveryConfirmation() {
        val profile = Fixtures.profile(flash = "boot", products = "pineapple", erase = "cache")
        val d = policyFor(OperationStep.Erase("userdata"), DeviceMode.FASTBOOT_BOOTLOADER, profile) { wipeApprovals(it, backup = true) }
        assertTrue(d.toString(), d is SafetyDecision.Refused)
        assertTrue(codes(d).any { it == ViolationCode.PARTITION_CRITICAL || it == ViolationCode.PARTITION_NOT_ALLOWED })
    }

    @Test fun otherErasesStayRefusedForTheNord4Profile() {
        for (p in listOf("persist", "modemst1", "modemst2", "fsg", "abl_a", "boot_a", "super", "misc")) {
            val d = policyFor(OperationStep.Erase(p), DeviceMode.FASTBOOT_BOOTLOADER) { wipeApprovals(it, backup = true).copy(eraseConfirmedPartitions = setOf(p)) }
            assertTrue("erase $p must be refused: $d", d is SafetyDecision.Refused)
        }
    }

    @Test fun endToEndWipeSendsEraseUserdataThenEraseMetadataThenRebootInTheOrderPlanned() {
        for (userspace in listOf("no", "yes")) {
            val profile = nord4()
            val plan = RestorePlanner.buildDataWipe(profile, RebootTarget.NORMAL)
            val device = FakeFastbootDevice(nord4Vars + mapOf("is-userspace" to userspace))
            val rig = Fixtures.rig(device)
            val verified = Fixtures.verify(rig, profile)
            val approvals = wipeApprovals(plan, backup = true).copy(manualTargetProduct = "pineapple")
            val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, null, approvals), CancelSignal.NEVER)
            assertEquals("userspace=$userspace ${report.outcomes}", OverallStatus.SUCCEEDED, report.overall)
            assertEquals(listOf("erase:userdata", "erase:metadata", "reboot"), device.commands.filter { it.startsWith("erase:") || it == "reboot" })
            assertTrue(device.flashed.isEmpty())
        }
    }

    @Test fun withoutTheBackupConfirmationNothingIsSentToThePhone() {
        val profile = nord4()
        val plan = RestorePlanner.buildDataWipe(profile)
        val device = FakeFastbootDevice(nord4Vars)
        val rig = Fixtures.rig(device)
        val verified = Fixtures.verify(rig, profile)
        val approvals = wipeApprovals(plan, backup = false).copy(manualTargetProduct = "pineapple")
        val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, null, approvals), CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(device.destructiveCommands.isEmpty())
    }

    @Test fun aFailedWipeCanBeResumedAtTheStepThatFailed() {
        val profile = nord4()
        val plan = RestorePlanner.buildDataWipe(profile)
        val device = FakeFastbootDevice(nord4Vars).apply { failErase = "Erase failed" }
        val rig = Fixtures.rig(device)
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verify(rig, profile), null, wipeApprovals(plan, backup = true).copy(manualTargetProduct = "pineapple"))
        val first = rig.engine.execute(ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.FAILED, first.overall)
        assertEquals(0, first.resume!!.nextIndex)
        device.failErase = null
        rig.engine.reset()
        val second = rig.engine.execute(ctx, CancelSignal.NEVER, resume = first.resume)
        assertEquals(second.outcomes.toString(), OverallStatus.SUCCEEDED, second.overall)
    }
}

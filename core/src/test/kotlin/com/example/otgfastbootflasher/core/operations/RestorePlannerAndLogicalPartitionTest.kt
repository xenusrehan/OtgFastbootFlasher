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
            // modem is permitted by the profile (phase 3, current slot only); the boot chain stays skipped.
            assertEquals(setOf("abl", "xbl"), bundle.skippedImages.map { it.basePartition }.toSet())
            assertEquals(listOf("modem_$s"), bundle.firmwareItems.map { it.targetPartition })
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
            assertTrue("modem is permitted, so nothing is skipped here: ${bundle.skippedImages}", bundle.skippedImages.isEmpty())
            assertEquals(listOf("modem_$slot"), bundle.firmwareItems.map { it.targetPartition })
            assertTrue(bundle.phase2Plan.problems.toString(), bundle.phase2Plan.isExecutable)
            assertTrue(bundle.phase2Plan.steps.contains(OperationStep.CreateLogicalPartition("odm_dlkm_$slot", 4096)))
        }
    }

    // ---------------------------------------------------------------- super space and leftover Virtual A/B snapshots

    private val MIB = 1L shl 20

    /** What FastbootD's `getvar all` lists: `is-logical:` and `partition-size:` for each partition in super, plus super itself. */
    private fun fastbootdVars(superBytes: Long, logical: Map<String, Long>, status: String = "none"): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out["partition-size:super"] = "0x%X".format(superBytes)
        out["snapshot-update-status"] = status
        out["is-logical:boot_a"] = "no"
        out["partition-size:boot_a"] = "0xC000000"
        for ((name, size) in logical) {
            out["is-logical:$name"] = "yes"
            out["partition-size:$name"] = "0x%X".format(size)
        }
        return out
    }

    @Test fun theOwnersRealPhoneDataShowsSuperIsFullOfLeftoverSnapshotsAndOxygenOsOnlyFitsOnceTheyAreGone() {
        // Numbers from the owner's Nord 4 in FastbootD (Axion installed) and from the OxygenOS payload image list.
        val vars = fastbootdVars(
            0x380000000L,
            linkedMapOf(
                "system_a" to 0x41BDB000L, "system_dlkm_a" to 0x652000L, "system_ext_a" to 0x7A800000L, "vendor_a" to 0x3BB71000L,
                "vendor_dlkm_a" to 0x2E8F000L, "odm_a" to 0x4A4FC000L, "product_a" to 0xDFA72000L,
                "system_a-cow" to 0x2F180000L, "product_a-cow" to 0xE086E000L, "odm_a-cow" to 0x4A9A2000L,
            ),
        )
        val gib = 1L shl 30
        val creating = linkedMapOf(
            "system_a" to (755.9 * MIB).toLong(), "system_ext_a" to (835.5 * MIB).toLong(), "system_dlkm_a" to (13.9 * MIB).toLong(),
            "product_a" to (6.1 * MIB).toLong(), "vendor_a" to (931.8 * MIB).toLong(), "vendor_dlkm_a" to (46.5 * MIB).toLong(),
            "odm_a" to (1.28 * gib).toLong(), "my_bigball_a" to 328L * 1024, "my_carrier_a" to 328L * 1024, "my_engineering_a" to 328L * 1024,
            "my_heytap_a" to 328L * 1024, "my_manifest_a" to 476L * 1024, "my_product_a" to (2.62 * gib).toLong(),
            "my_region_a" to 3L * MIB, "my_stock_a" to (2.87 * gib).toLong(),
        )
        val sevenTargets = setOf("system_a", "system_ext_a", "system_dlkm_a", "product_a", "vendor_a", "vendor_dlkm_a", "odm_a")
        val cows = setOf("system_a-cow", "product_a-cow", "odm_a-cow")

        val withoutCowCleanup = SuperSpace.evaluate(vars, removing = sevenTargets, creating = creating)!!
        assertFalse("with the 5.4 GiB of snapshots left in place OxygenOS does not fit", withoutCowCleanup.fits)
        assertTrue(withoutCowCleanup.shortByBytes in (600L * MIB)..(900L * MIB))

        val withCleanup = SuperSpace.evaluate(vars, removing = sevenTargets + cows, creating = creating)!!
        assertTrue(withCleanup.fits)
        assertTrue("about 4.7 GiB to spare", withCleanup.shortByBytes < -(4L * gib))
        assertEquals(emptyList<String>(), withCleanup.retainedNames)
    }

    @Test fun superSpaceCannotBeCheckedWithoutUserspaceInformation() {
        // Bootloader getvar all has partition-size:super but no is-logical entries.
        assertEquals(null, SuperSpace.evaluate(mapOf("partition-size:super" to "0x380000000"), emptySet(), mapOf("system_a" to 1L)))
        assertEquals(null, SuperSpace.evaluate(emptyMap(), emptySet(), emptyMap()))
        assertEquals(0x41BDB000L, SuperSpace.parseSize("0x41BDB000"))
        assertEquals(4096L, SuperSpace.parseSize("4096"))
        assertEquals(null, SuperSpace.parseSize("nonsense"))
    }

    private val smallPkg by lazy {
        Fixtures.pkg(listOf(Fixtures.image("system.img", (12 * MIB).toInt(), 3), Fixtures.image("vendor.img", (5 * MIB).toInt(), 5)))
    }

    @Test fun restoreDeletesTheActiveSlotsLeftoverSnapshotsFirstAndFitsThen() {
        val vars = fastbootdVars(
            48 * MIB,
            linkedMapOf("system_a" to 14 * MIB, "vendor_a" to 6 * MIB, "system_a-cow" to 7 * MIB, "vendor_a-cow" to 4 * MIB),
        )
        val b = RestorePlanner.build(smallPkg, nord4Profile(), currentSlot = "a", deviceVars = vars)
        assertTrue(b.blockingProblems.toString(), b.isReady)
        assertEquals(listOf("system_a-cow", "vendor_a-cow"), b.snapshotDeletes)
        assertTrue(b.superSpace!!.fits)
        val steps = b.phase2Plan.steps
        assertEquals(
            listOf("system_a-cow", "vendor_a-cow", "system_a", "vendor_a"),
            steps.filterIsInstance<OperationStep.DeleteLogicalPartition>().map { it.partition },
        )
        assertTrue("snapshots go before anything real is deleted", steps[0] is OperationStep.DeleteLogicalPartition && steps[1] is OperationStep.DeleteLogicalPartition)
        assertTrue(b.phase2Plan.problems.toString(), b.phase2Plan.isExecutable)
    }

    @Test fun restoreIsBlockedBeforeAnyDeleteWhenTheOtherSlotsSnapshotsKeepSuperFull() {
        val vars = fastbootdVars(
            48 * MIB,
            linkedMapOf("system_a" to 14 * MIB, "vendor_a" to 6 * MIB, "system_b-cow" to 14 * MIB, "vendor_b-cow" to 7 * MIB),
        )
        val b = RestorePlanner.build(smallPkg, nord4Profile(), currentSlot = "a", deviceVars = vars)
        assertFalse(b.isReady)
        assertTrue(b.blockingProblems.toString(), b.blockingProblems.any { it.contains("Not enough room in 'super'") && it.contains("system_b-cow") })
        assertEquals("the inactive slot is never touched", emptyList<String>(), b.snapshotDeletes)
    }

    @Test fun restoreIsBlockedWhileAnAndroidUpdateIsPending() {
        val vars = fastbootdVars(48 * MIB, linkedMapOf("system_a" to 14 * MIB), status = "merging")
        val b = RestorePlanner.build(smallPkg, nord4Profile(), currentSlot = "a", deviceVars = vars)
        assertFalse(b.isReady)
        assertTrue(b.blockingProblems.toString(), b.blockingProblems.any { it.contains("snapshot-update-status 'merging'") })
    }

    @Test fun withoutFastbootdInformationThePlannerPlansNoSnapshotCleanupAndNoCheck() {
        val b = RestorePlanner.build(smallPkg, nord4Profile(), currentSlot = "a")
        assertTrue(b.isReady)
        assertEquals(emptyList<String>(), b.snapshotDeletes)
        assertEquals(null, b.superSpace)
        assertEquals(2, b.phase2Plan.steps.filterIsInstance<OperationStep.DeleteLogicalPartition>().size)
    }

    // ---- the safety policy and snapshot deletion

    private fun policyForDelete(partition: String, mode: DeviceMode = DeviceMode.FASTBOOTD, confirmed: Set<String> = setOf(partition)): SafetyDecision {
        val profile = nord4Profile()
        val step = OperationStep.DeleteLogicalPartition(partition)
        val plan = OperationPlan.create(listOf(step), profile.id, null)
        val snap = Fixtures.snapshot(product = "pineapple", variant = "CPH2661", mode = mode)
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verifiedFor(profile, snap), null, Approvals(confirmedPlanHash = plan.hash, manualTargetProduct = "pineapple", manualPartitions = confirmed))
        return SafetyPolicy.standard().evaluate(step, ctx, LiveState(snap, snap.sessionId, true))
    }

    private fun codes(d: SafetyDecision) = (d as SafetyDecision.Refused).violations.map { it.code }

    @Test fun deletingALeftoverSnapshotOfAnAllowedLogicalPartitionIsAllowedWithItsConfirmation() {
        assertEquals(SafetyDecision.Allowed, policyForDelete("system_a-cow"))
        assertEquals(SafetyDecision.Allowed, policyForDelete("odm_a-cow"))
    }

    @Test fun deletingASnapshotStillNeedsConfirmationAndFastbootd() {
        assertTrue(ViolationCode.MANUAL_CONFIRMATION_REQUIRED in codes(policyForDelete("system_a-cow", confirmed = emptySet())))
        assertTrue(ViolationCode.MODE_NOT_ALLOWED in codes(policyForDelete("system_a-cow", mode = DeviceMode.FASTBOOT_BOOTLOADER)))
    }

    @Test fun aSnapshotOfAnythingNotAllowedOrNotLogicalIsRefused() {
        assertTrue(ViolationCode.PARTITION_NOT_ALLOWED in codes(policyForDelete("modem_a-cow")))
        assertTrue(ViolationCode.PARTITION_NOT_ALLOWED in codes(policyForDelete("boot_a-cow")))
        assertTrue(ViolationCode.PARTITION_NOT_ALLOWED in codes(policyForDelete("userdata-cow")))
        assertTrue(ViolationCode.PARTITION_NOT_ALLOWED in codes(policyForDelete("-cow")))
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
            assertFalse("phases 1 and 2 never touch the radio firmware (that is phase 3)", fastbootdDevice.flashed.containsKey("modem") || fastbootdDevice.flashed.containsKey("modem_$slot"))
            assertFalse(bootloaderDevice.flashed.containsKey("modem") || bootloaderDevice.flashed.containsKey("modem_$slot"))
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

    @Test fun oplusRestoreWarnsWithoutFabricatingMissingMyCompanyOrMyPreload() {
        val profile = nord4Profile()
        val pkg = Fixtures.pkg(
            listOf(
                Fixtures.image("system.img", (12 * MIB).toInt(), 1),
                Fixtures.image("my_stock.img", (5 * MIB).toInt(), 2),
            ),
        )
        val vars = fastbootdVars(
            512 * MIB,
            linkedMapOf("system_a" to 12 * MIB, "my_preload_a" to 4096L),
        )
        val b = RestorePlanner.build(pkg, profile, currentSlot = "a", deviceVars = vars)
        assertTrue(b.blockingProblems.toString(), b.isReady)
        assertEquals(listOf("my_company_a", "my_preload_a"), b.missingOplusPartitions)
        assertFalse(b.phase2Plan.steps.any {
            (it is OperationStep.CreateLogicalPartition && (it.partition.startsWith("my_company") || it.partition.startsWith("my_preload"))) ||
                (it is OperationStep.ResizeLogicalPartition && (it.partition.startsWith("my_company") || it.partition.startsWith("my_preload")))
        })
    }

    @Test fun oplusRestoreClearsMissingWarningWhenGenuineMyCompanyAndMyPreloadExist() {
        val profile = nord4Profile()
        val pkg = Fixtures.pkg(
            listOf(
                Fixtures.image("system.img", (12 * MIB).toInt(), 1),
                Fixtures.image("my_stock.img", (5 * MIB).toInt(), 2),
            ),
        )
        val vars = fastbootdVars(
            512 * MIB,
            linkedMapOf("system_a" to 12 * MIB, "my_company_a" to 335_872L, "my_preload_a" to 471_760_896L),
        )
        val b = RestorePlanner.build(pkg, profile, currentSlot = "a", deviceVars = vars)
        assertTrue(b.blockingProblems.toString(), b.isReady)
        assertEquals(emptyList<String>(), b.missingOplusPartitions)
    }

    @Test fun withExtraLogicalImagesInjectsOnlyMissingBasesAndNeverOverwritesGenuinePartition() {
        val profile = nord4Profile()
        val basePkg = Fixtures.pkg(
            listOf(
                Fixtures.image("system.img", (12 * MIB).toInt(), 1),
                Fixtures.image("my_stock.img", (5 * MIB).toInt(), 2),
            ),
        )
        val extras = Fixtures.pkg(
            listOf(
                Fixtures.image("my_company.img", 335_872, 10),
                Fixtures.image("my_preload.img", 2_150_400, 11),
            ),
        ).images
        // Phone already has genuine my_preload_a (450 MiB) and is only missing my_company_a
        val vars = fastbootdVars(
            512 * MIB,
            linkedMapOf("system_a" to 12 * MIB, "my_preload_a" to 471_760_896L),
        )
        val missingTargets = RestorePlanner.findMissingOplusPartitions(vars, "a", profile)
        assertEquals(listOf("my_company_a"), missingTargets)
        val missingBases = missingTargets.map { it.removeSuffix("_a").removeSuffix("_b") }.toSet()
        val merged = basePkg.withExtraLogicalImages(extras, onlyBases = missingBases)
        val b = RestorePlanner.build(merged, profile, currentSlot = "a", deviceVars = vars)
        assertTrue(b.blockingProblems.toString(), b.isReady)
        assertEquals(emptyList<String>(), b.missingOplusPartitions)
        assertTrue(b.logicalItems.any { it.targetPartition == "my_company_a" })
        assertFalse(b.logicalItems.any { it.targetPartition == "my_preload_a" })
        // Does not duplicate if called again
        assertEquals(merged.images.size, merged.withExtraLogicalImages(extras, onlyBases = missingBases).images.size)
    }
}

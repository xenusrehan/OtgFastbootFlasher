package com.example.otgfastbootflasher.core.safety

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceSnapshot
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage
import com.example.otgfastbootflasher.core.operations.OperationPlan
import com.example.otgfastbootflasher.core.operations.OperationStep
import com.example.otgfastbootflasher.core.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests of the decision logic itself (no device, no engine). */
class SafetyPolicyTest {
    private val policy = SafetyPolicy.standard()

    /** A scenario in which a flash of boot.img is allowed. Tests change exactly one thing and expect a refusal. */
    private class Scenario(
        val profile: DeviceProfile = Fixtures.profile(),
        val live: DeviceSnapshot = Fixtures.snapshot(),
        val pkg: FirmwarePackage = Fixtures.pkg(),
        val checksum: ChecksumState = ChecksumState.MATCHED,
    ) {
        val plan: OperationPlan = Fixtures.flashPlan(pkg)
        val verified = Fixtures.verifiedFor(profile, Fixtures.snapshot())
        val step: OperationStep = plan.steps.first()
        var approvals = Fixtures.approvalsFor(plan)
        fun ctx(profileOverride: DeviceProfile? = profile) = Fixtures.ctx(plan, profileOverride, verified, pkg, approvals, checksum)
        fun liveState(connected: Boolean = true, session: Long = live.sessionId) = LiveState(live, session, connected)
    }

    private fun SafetyPolicy.run(s: Scenario, session: Long = s.live.sessionId, connected: Boolean = true) =
        evaluate(s.step, s.ctx(), s.liveState(connected, session))

    private fun assertRefused(d: SafetyDecision, vararg codes: ViolationCode) {
        assertTrue("expected refusal, got $d", d is SafetyDecision.Refused)
        codes.forEach { assertTrue("expected $it in ${(d as SafetyDecision.Refused).violations.map { v -> v.code }}", d.has(it)) }
    }

    @Test fun baselineScenarioIsAllowedSoTheRefusalTestsAreMeaningful() {
        assertEquals(SafetyDecision.Allowed, policy.run(Scenario()))
    }

    // ------------------------------------------------------------ identity

    @Test fun unknownDeviceCannotBeFlashed_noVerifiedIdentity() {
        val s = Scenario()
        val d = policy.evaluate(s.step, Fixtures.ctx(s.plan, s.profile, null, s.pkg, s.approvals), s.liveState())
        assertRefused(d, ViolationCode.IDENTITY_UNVERIFIED)
    }

    @Test fun unknownDeviceCannotBeFlashed_noProfile() {
        val s = Scenario()
        assertRefused(policy.evaluate(s.step, s.ctx(null), s.liveState()), ViolationCode.NO_PROFILE)
    }

    @Test fun unknownDeviceCannotBeFlashed_noProductReported() {
        val s = Scenario(live = Fixtures.snapshot(product = null))
        assertRefused(policy.run(s), ViolationCode.IDENTITY_UNAVAILABLE)
    }

    @Test fun missingLiveReadingIsRefused() {
        val s = Scenario()
        assertRefused(policy.evaluate(s.step, s.ctx(), LiveState(null, 1, true)), ViolationCode.IDENTITY_UNAVAILABLE)
    }

    @Test fun mismatchedProductIsRefusedAndBothValuesAreShown() {
        val s = Scenario(live = Fixtures.snapshot(product = "otherprod"))
        val d = policy.run(s) as SafetyDecision.Refused
        val v = d.violations.first { it.code == ViolationCode.PRODUCT_MISMATCH }
        assertEquals("testprod", v.expected)
        assertEquals("otherprod", v.detected)
        assertTrue(v.message.contains("otherprod") && v.message.contains("testprod"))
    }

    @Test fun productMatchingIsExactNoCaseFolding() {
        val s = Scenario(live = Fixtures.snapshot(product = "TESTPROD"))
        assertRefused(policy.run(s), ViolationCode.PRODUCT_MISMATCH)
    }

    @Test fun variantConstraintIsEnforced() {
        val profile = Fixtures.profile(variants = "TV9")
        val s = Scenario(profile = profile, live = Fixtures.snapshot(variant = "TV1"))
        assertRefused(policy.run(s), ViolationCode.VARIANT_MISMATCH)
    }

    @Test fun unverifiedProfileBlocksEverythingEvenWhenProductMatches() {
        val s = Scenario(profile = Fixtures.profile(verified = false))
        assertRefused(policy.run(s), ViolationCode.PROFILE_UNVERIFIED)
    }

    @Test fun contradictoryIdentityIsRefused() {
        val s = Scenario(live = Fixtures.snapshot(consistent = false))
        assertRefused(policy.run(s), ViolationCode.IDENTITY_INCONSISTENT)
    }

    @Test fun adbOrUnknownModeIsRefused() {
        assertRefused(policy.run(Scenario(live = Fixtures.snapshot(mode = DeviceMode.ADB))), ViolationCode.MODE_NOT_ALLOWED)
        assertRefused(policy.run(Scenario(live = Fixtures.snapshot(mode = DeviceMode.UNKNOWN))), ViolationCode.MODE_NOT_ALLOWED)
    }

    @Test fun reconnectionRequiresNewVerification() {
        val s = Scenario()
        // The verification happened in session 1; the device has since been reconnected (session 2).
        val live2 = Fixtures.snapshot(session = 2)
        val d = policy.evaluate(s.step, s.ctx(), LiveState(live2, 2, true))
        assertRefused(d, ViolationCode.SESSION_CHANGED)
    }

    @Test fun staleReadingFromEarlierSessionIsRefused() {
        val s = Scenario()
        assertRefused(policy.run(s, session = 5), ViolationCode.SESSION_CHANGED)
    }

    @Test fun modeChangeAfterVerificationIsRefused() {
        val s = Scenario(live = Fixtures.snapshot(mode = DeviceMode.FASTBOOTD))
        assertRefused(policy.run(s), ViolationCode.IDENTITY_CHANGED)
    }

    @Test fun deviceReplacedAfterVerificationIsRefused() {
        val s = Scenario(live = Fixtures.snapshot(serial = "DIFFERENT-SERIAL"))
        assertRefused(policy.run(s), ViolationCode.IDENTITY_CHANGED)
    }

    @Test fun disconnectedDeviceIsRefusedForDestructiveSteps() {
        assertRefused(policy.run(Scenario(), connected = false), ViolationCode.NOT_CONNECTED)
    }

    // ------------------------------------------------------------ approvals can add requirements but never remove checks

    @Test fun unconfirmedOrEditedPlanIsRefused() {
        val s = Scenario()
        s.approvals = s.approvals.copy(confirmedPlanHash = null)
        assertRefused(policy.run(s), ViolationCode.NO_PLAN_APPROVAL)
        s.approvals = s.approvals.copy(confirmedPlanHash = "0".repeat(64))
        assertRefused(policy.run(s), ViolationCode.NO_PLAN_APPROVAL)
    }

    @Test fun allConfirmationsTogetherStillCannotOverrideAMismatch() {
        val s = Scenario(live = Fixtures.snapshot(product = "otherprod"))
        s.approvals = s.approvals.copy(manualTargetProduct = "otherprod", unlockBackupConfirmed = true, unlockConfirmedForProduct = "otherprod")
        assertRefused(policy.run(s), ViolationCode.PRODUCT_MISMATCH)
    }

    // ------------------------------------------------------------ partitions

    @Test fun partitionNotOnAllowlistIsRefused() {
        val pkg = Fixtures.pkg(listOf(Fixtures.image("dtbo.img")))
        val plan = Fixtures.flashPlan(pkg, partition = "dtbo", imageName = "dtbo.img")
        val profile = Fixtures.profile()
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verifiedFor(profile, Fixtures.snapshot()), pkg, Fixtures.approvalsFor(plan, setOf("dtbo")))
        assertRefused(policy.evaluate(plan.steps.first(), ctx, LiveState(Fixtures.snapshot(), 1, true)), ViolationCode.PARTITION_NOT_ALLOWED)
    }

    @Test fun criticalPartitionsNeedAnExplicitPermitEvenWhenAllowlisted() {
        val pkg = Fixtures.pkg(listOf(Fixtures.image("xbl.img")))
        val plan = Fixtures.flashPlan(pkg, partition = "xbl", imageName = "xbl.img")
        val noPermit = Fixtures.profile(flash = "xbl")
        val withPermit = Fixtures.profile(flash = "xbl", critical = "xbl")
        fun run(p: DeviceProfile) = policy.evaluate(
            plan.steps.first(),
            Fixtures.ctx(plan, p, Fixtures.verifiedFor(p, Fixtures.snapshot()), pkg, Fixtures.approvalsFor(plan, setOf("xbl"))),
            LiveState(Fixtures.snapshot(), 1, true),
        )
        assertRefused(run(noPermit), ViolationCode.PARTITION_CRITICAL)
        assertEquals(SafetyDecision.Allowed, run(withPermit))
    }

    @Test fun slotSuffixDoesNotHideACriticalPartition() {
        val pkg = Fixtures.pkg(listOf(Fixtures.image("xbl.img")))
        val plan = Fixtures.flashPlan(pkg, partition = "xbl_a", imageName = "xbl.img")
        val p = Fixtures.profile(flash = "xbl_a")
        val d = policy.evaluate(plan.steps.first(), Fixtures.ctx(plan, p, Fixtures.verifiedFor(p, Fixtures.snapshot()), pkg, Fixtures.approvalsFor(plan, setOf("xbl_a"))), LiveState(Fixtures.snapshot(), 1, true))
        assertRefused(d, ViolationCode.PARTITION_CRITICAL)
    }

    @Test fun imageNamesDoNotImplyTheirPartition() {
        // boot.img offered for 'vendor_boot' is allowed only if the user maps and confirms exactly that.
        val pkg = Fixtures.pkg(listOf(Fixtures.image("boot.img")))
        val plan = Fixtures.flashPlan(pkg, partition = "vendor_boot", imageName = "boot.img")
        val p = Fixtures.profile()
        val ctx = Fixtures.ctx(plan, p, Fixtures.verifiedFor(p, Fixtures.snapshot()), pkg, Fixtures.approvalsFor(plan, setOf("boot")))
        assertRefused(policy.evaluate(plan.steps.first(), ctx, LiveState(Fixtures.snapshot(), 1, true)), ViolationCode.MANUAL_CONFIRMATION_REQUIRED)
    }

    // ------------------------------------------------------------ firmware

    @Test fun packageWithoutManualConfirmationIsRefused() {
        val s = Scenario()
        s.approvals = s.approvals.copy(manualTargetProduct = null)
        assertRefused(policy.run(s), ViolationCode.MANUAL_CONFIRMATION_REQUIRED)
        s.approvals = Fixtures.approvalsFor(s.plan, partitions = emptySet())
        assertRefused(policy.run(s), ViolationCode.MANUAL_CONFIRMATION_REQUIRED)
        s.approvals = Fixtures.approvalsFor(s.plan, product = "somethingelse")
        assertRefused(policy.run(s), ViolationCode.MANUAL_CONFIRMATION_REQUIRED)
    }

    @Test fun manifestForAnotherProductIsRefused() {
        val pkg = Fixtures.pkg(texts = mapOf("android-info.txt" to "require board=avalon"))
        assertRefused(policy.run(Scenario(pkg = pkg)), ViolationCode.FIRMWARE_INCOMPATIBLE)
    }

    @Test fun manifestForMatchingProductWithTrustedChecksumNeedsNoManualConfirmation() {
        val pkg = Fixtures.pkg(texts = mapOf("android-info.txt" to "require board=testprod"))
        val s = Scenario(pkg = pkg)
        s.approvals = s.approvals.copy(manualTargetProduct = null, manualPartitions = emptySet())
        assertEquals(SafetyDecision.Allowed, policy.run(s))
    }

    @Test fun manifestThatDeclaresNoProductIsNeverTrusted() {
        val pkg = Fixtures.pkg(texts = mapOf("android-info.txt" to "# no requirements at all\n"))
        val s = Scenario(pkg = pkg) // checksum MATCHED
        s.approvals = s.approvals.copy(manualTargetProduct = null, manualPartitions = emptySet())
        assertRefused(policy.run(s), ViolationCode.MANUAL_CONFIRMATION_REQUIRED)
    }

    @Test fun manifestIsNotTrustedWithoutAMatchingChecksum() {
        val pkg = Fixtures.pkg(texts = mapOf("android-info.txt" to "require board=testprod"))
        val s = Scenario(pkg = pkg, checksum = ChecksumState.NOT_PROVIDED)
        s.approvals = s.approvals.copy(manualTargetProduct = null, manualPartitions = emptySet())
        assertRefused(policy.run(s), ViolationCode.MANUAL_CONFIRMATION_REQUIRED, ViolationCode.CHECKSUM_REQUIRED)
    }

    @Test fun manifestWithRequirementsWeCannotCheckIsNotTrusted() {
        val pkg = Fixtures.pkg(texts = mapOf("android-info.txt" to "require board=testprod\nrequire version-baseband=9"))
        val s = Scenario(pkg = pkg)
        s.approvals = s.approvals.copy(manualTargetProduct = null, manualPartitions = emptySet())
        assertRefused(policy.run(s), ViolationCode.MANUAL_CONFIRMATION_REQUIRED)
    }

    @Test fun bootloaderVersionRequirementIsEnforced() {
        val pkg = Fixtures.pkg(texts = mapOf("android-info.txt" to "require board=testprod\nrequire version-bootloader=BL-9.9"))
        assertRefused(policy.run(Scenario(pkg = pkg)), ViolationCode.FIRMWARE_VERSION_MISMATCH)
    }

    @Test fun manifestPartitionDeclarationIsEnforced() {
        val img = Fixtures.image("boot.img")
        val sha = com.example.otgfastbootflasher.core.firmware.Sha256.hex(img.bytes)
        val manifest = "manifest-format: 1\nproduct: testprod\nimage: boot.img -> vendor_boot sha256=$sha\n"
        val pkg = Fixtures.pkg(listOf(img), mapOf("otg-manifest.txt" to manifest))
        val s = Scenario(pkg = pkg) // plan flashes boot.img into 'boot', manifest says 'vendor_boot'
        assertRefused(policy.run(s), ViolationCode.FIRMWARE_INCOMPATIBLE)
    }

    @Test fun corruptedPackageIsRefused() {
        val pkg = Fixtures.pkg(listOf(Fixtures.image("boot.img"), Fixtures.image("boot.img", seed = 5)))
        assertTrue(pkg.hasBlockingProblems)
        val s = Scenario(pkg = pkg)
        assertRefused(policy.run(s), ViolationCode.PACKAGE_PROBLEMS)
    }

    @Test fun imageLargerThanMaxDownloadIsRefused() {
        val s = Scenario(live = Fixtures.snapshot(maxDl = 1024))
        assertRefused(policy.run(s), ViolationCode.IMAGE_TOO_LARGE)
        assertRefused(policy.run(Scenario(live = Fixtures.snapshot(maxDl = null))), ViolationCode.IMAGE_TOO_LARGE)
    }

    @Test fun planThatDiffersFromThePackageImageIsRefused() {
        val s = Scenario()
        val tampered = OperationStep.Flash("boot", "boot.img", s.pkg.image("boot.img")!!.size, "f".repeat(64))
        val plan = OperationPlan.create(listOf(tampered), "test-device", s.pkg.label)
        val ctx = Fixtures.ctx(plan, s.profile, s.verified, s.pkg, Fixtures.approvalsFor(plan))
        assertRefused(policy.evaluate(tampered, ctx, s.liveState()), ViolationCode.IMAGE_CHANGED)
    }

    // ------------------------------------------------------------ checksum

    @Test fun checksumMismatchAlwaysBlocksEvenWhenChecksumsAreOptional() {
        val lenient = SafetyPolicy.standard(SafetyConfig(requireTrustedChecksum = false))
        val s = Scenario(checksum = ChecksumState.MISMATCH)
        assertRefused(lenient.run(s), ViolationCode.CHECKSUM_MISMATCH)
        assertRefused(policy.run(s), ViolationCode.CHECKSUM_MISMATCH)
    }

    @Test fun missingChecksumBlocksOnlyWhenRequired() {
        val s = Scenario(checksum = ChecksumState.NOT_PROVIDED)
        assertRefused(policy.run(s), ViolationCode.CHECKSUM_REQUIRED)
        assertEquals(SafetyDecision.Allowed, SafetyPolicy.standard(SafetyConfig(requireTrustedChecksum = false)).run(s))
    }

    // ------------------------------------------------------------ erase

    private fun eraseCtx(partition: String, profile: DeviceProfile, confirmed: Set<String>): Triple<OperationStep, SafetyContext, LiveState> {
        val step = OperationStep.Erase(partition)
        val plan = OperationPlan.create(listOf(step), "test-device", null)
        val approvals = Approvals(confirmedPlanHash = plan.hash, eraseConfirmedPartitions = confirmed)
        return Triple(step, Fixtures.ctx(plan, profile, Fixtures.verifiedFor(profile, Fixtures.snapshot()), null, approvals), LiveState(Fixtures.snapshot(), 1, true))
    }

    @Test fun eraseIsDisabledByDefaultBecauseTheAllowlistIsEmpty() {
        val (step, ctx, live) = eraseCtx("cache", Fixtures.profile(), setOf("cache"))
        assertRefused(policy.evaluate(step, ctx, live), ViolationCode.PARTITION_NOT_ALLOWED)
    }

    @Test fun unknownPartitionCannotBeErased() {
        val (step, ctx, live) = eraseCtx("mystery_part", Fixtures.profile(erase = "cache"), setOf("mystery_part"))
        assertRefused(policy.evaluate(step, ctx, live), ViolationCode.PARTITION_NOT_ALLOWED)
    }

    @Test fun userdataAndMetadataCannotBeErasedWithoutACriticalPermit() {
        listOf("userdata", "metadata").forEach {
            val (step, ctx, live) = eraseCtx(it, Fixtures.profile(erase = it), setOf(it))
            assertRefused(policy.evaluate(step, ctx, live), ViolationCode.PARTITION_CRITICAL)
        }
    }

    @Test fun genericEraseAllIsNeverAccepted() {
        listOf("all", "ALL", "*").forEach {
            val plan = OperationPlan.create(listOf(OperationStep.Erase(it)), "test-device", null)
            assertFalse("plan erasing '$it' must not be executable", plan.isExecutable)
        }
        // ...and even if such a plan were somehow evaluated, the policy refuses it on its own.
        val (step, ctx, live) = eraseCtx("all", Fixtures.profile(erase = "all"), setOf("all"))
        assertRefused(policy.evaluate(step, ctx, live), ViolationCode.PARTITION_NOT_ALLOWED, ViolationCode.INVALID_PLAN)
    }

    @Test fun eraseNeedsItsOwnConfirmation() {
        val (step, ctx, live) = eraseCtx("cache", Fixtures.profile(erase = "cache"), emptySet())
        assertRefused(policy.evaluate(step, ctx, live), ViolationCode.ERASE_NOT_CONFIRMED)
        val (s2, c2, l2) = eraseCtx("cache", Fixtures.profile(erase = "cache"), setOf("cache"))
        assertEquals(SafetyDecision.Allowed, policy.evaluate(s2, c2, l2))
    }

    // ------------------------------------------------------------ unlock

    private fun unlockEval(
        profile: DeviceProfile = Fixtures.profile(allowUnlock = true),
        approvals: (OperationPlan) -> Approvals = { Approvals(confirmedPlanHash = it.hash, unlockBackupConfirmed = true, unlockConfirmedForProduct = Fixtures.PRODUCT) },
        live: DeviceSnapshot = Fixtures.snapshot(),
    ): SafetyDecision {
        val plan = OperationPlan.create(listOf(OperationStep.Unlock), "test-device", null)
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verifiedFor(profile, Fixtures.snapshot()), null, approvals(plan))
        return policy.evaluate(OperationStep.Unlock, ctx, LiveState(live, live.sessionId, true))
    }

    @Test fun unlockWithAllConfirmationsIsAllowed() = assertEquals(SafetyDecision.Allowed, unlockEval())

    @Test fun unlockCannotHappenWithoutBackupConfirmation() {
        assertRefused(unlockEval(approvals = { Approvals(confirmedPlanHash = it.hash, unlockConfirmedForProduct = Fixtures.PRODUCT) }), ViolationCode.UNLOCK_NOT_CONFIRMED)
    }

    @Test fun unlockCannotHappenWithoutTheSeparateConfirmationNamingTheDevice() {
        assertRefused(unlockEval(approvals = { Approvals(confirmedPlanHash = it.hash, unlockBackupConfirmed = true) }), ViolationCode.UNLOCK_NOT_CONFIRMED)
        assertRefused(unlockEval(approvals = { Approvals(confirmedPlanHash = it.hash, unlockBackupConfirmed = true, unlockConfirmedForProduct = "wrongprod") }), ViolationCode.UNLOCK_NOT_CONFIRMED)
    }

    @Test fun unlockNeedsProfilePermission() {
        assertRefused(unlockEval(profile = Fixtures.profile(allowUnlock = false)), ViolationCode.UNLOCK_NOT_PERMITTED)
    }

    @Test fun unlockIsRefusedWhenStateIsAmbiguousOrAlreadyUnlockedOrNotInBootloaderMode() {
        assertRefused(unlockEval(live = Fixtures.snapshot(unlocked = null)), ViolationCode.UNLOCK_STATE_AMBIGUOUS)
        assertRefused(unlockEval(live = Fixtures.snapshot(unlocked = true)), ViolationCode.ALREADY_UNLOCKED)
        assertRefused(unlockEval(live = Fixtures.snapshot(mode = DeviceMode.FASTBOOTD)), ViolationCode.MODE_NOT_ALLOWED)
    }

    @Test fun selectingAFirmwarePackageDoesNotUnlock() {
        // A flash plan never contains an Unlock step, and the plan validator forbids mixing categories.
        val plan = OperationPlan.create(listOf(OperationStep.Unlock, OperationStep.Flash("boot", "boot.img", 10, "a".repeat(64))), "p", null)
        assertFalse(plan.isExecutable)
    }

    // ------------------------------------------------------------ slots

    @Test fun slotChangeNeedsProfilePermissionAndAValidSlot() {
        fun eval(profile: DeviceProfile, slot: String, count: Int? = 2): SafetyDecision {
            val step = OperationStep.SetActiveSlot(slot)
            val plan = OperationPlan.create(listOf(step), "test-device", null)
            val snap = Fixtures.snapshot(slotCount = count)
            val ctx = Fixtures.ctx(plan, profile, Fixtures.verifiedFor(profile, snap), null, Approvals(confirmedPlanHash = plan.hash))
            return policy.evaluate(step, ctx, LiveState(snap, 1, true))
        }
        assertRefused(eval(Fixtures.profile(allowSlot = false), "b"), ViolationCode.SLOT_CHANGE_NOT_PERMITTED)
        assertRefused(eval(Fixtures.profile(allowSlot = true), "c"), ViolationCode.SLOT_INVALID)
        assertRefused(eval(Fixtures.profile(allowSlot = true), "b", count = null), ViolationCode.SLOT_INVALID)
        assertRefused(eval(Fixtures.profile(allowSlot = true), "b", count = 1), ViolationCode.SLOT_INVALID)
        assertEquals(SafetyDecision.Allowed, eval(Fixtures.profile(allowSlot = true), "b"))
    }

    // ------------------------------------------------------------ plans

    @Test fun rebootIsNotDestructiveButStillNeedsAConnection() {
        val plan = OperationPlan.create(listOf(OperationStep.Reboot(com.example.otgfastbootflasher.core.operations.RebootTarget.NORMAL)), null, null)
        val ctx = Fixtures.ctx(plan, null, null, null, Approvals())
        assertEquals(SafetyDecision.Allowed, policy.evaluate(plan.steps.first(), ctx, LiveState(null, 1, true)))
        assertRefused(policy.evaluate(plan.steps.first(), ctx, LiveState(null, 1, false)), ViolationCode.NOT_CONNECTED)
    }

    @Test fun invalidPlanIsRefusedByThePolicyToo() {
        val bad = OperationPlan.create(emptyList(), "p", null)
        val s = Scenario()
        val ctx = Fixtures.ctx(bad, s.profile, s.verified, s.pkg, Approvals(confirmedPlanHash = bad.hash))
        assertRefused(policy.evaluate(s.step, ctx, s.liveState()), ViolationCode.INVALID_PLAN)
    }
}

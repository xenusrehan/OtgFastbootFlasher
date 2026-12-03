package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceProfileParser
import com.example.otgfastbootflasher.core.device.PartitionClasses
import com.example.otgfastbootflasher.core.device.ProfileMatcher
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.FirmwareLoader
import com.example.otgfastbootflasher.core.logging.OperationLog
import com.example.otgfastbootflasher.core.safety.Approvals
import com.example.otgfastbootflasher.core.safety.LiveState
import com.example.otgfastbootflasher.core.safety.SafetyDecision
import com.example.otgfastbootflasher.core.safety.IdentityVerdict
import com.example.otgfastbootflasher.core.safety.IdentityVerifier
import com.example.otgfastbootflasher.core.safety.SafetyConfig
import com.example.otgfastbootflasher.core.safety.SafetyPolicy
import com.example.otgfastbootflasher.core.safety.ViolationCode
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import com.example.otgfastbootflasher.core.testing.ZipBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * End-to-end safety tests: a real [OperationEngine] drives a real [com.example.otgfastbootflasher.core.fastboot.FastbootClient]
 * against a scripted fake device. The key assertion everywhere is on what the DEVICE received (`destructiveCommands`),
 * not on what the engine claims.
 */
class OperationEngineSafetyTest {
    @get:Rule val tmp = TemporaryFolder()

    private val profile = Fixtures.profile(erase = "cache")
    private fun noCancel() = CancelSignal.NEVER

    private fun flashSetup(device: FakeFastbootDevice = FakeFastbootDevice(), policy: SafetyPolicy = SafetyPolicy.standard(SafetyConfig(requireTrustedChecksum = false))): Setup {
        val rig = Fixtures.rig(device, policy)
        val pkg = Fixtures.pkg()
        val plan = Fixtures.flashPlan(pkg)
        val verified = Fixtures.verify(rig, profile)
        return Setup(rig, pkg, plan, verified)
    }

    private class Setup(val rig: Fixtures.Rig, val pkg: com.example.otgfastbootflasher.core.firmware.FirmwarePackage, val plan: OperationPlan, val verified: com.example.otgfastbootflasher.core.safety.VerifiedIdentity) {
        val device get() = rig.device
        fun ctx(approvals: Approvals = Fixtures.approvalsFor(plan), checksum: ChecksumState = ChecksumState.MATCHED) =
            Fixtures.ctx(plan, verified.profile, verified, pkg, approvals, checksum)
    }

    // ------------------------------------------------------------------ happy path (so refusals are meaningful)

    @Test fun verifiedDeviceWithConfirmedPlanIsFlashed() {
        val s = flashSetup()
        val report = s.rig.engine.execute(s.ctx(), noCancel())
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
        assertTrue(s.pkg.image("boot.img")!!.source.open().use { it.readBytes() }.contentEquals(s.device.flashed["boot"]))
        assertEquals(OperationState.SUCCEEDED, s.rig.engine.state)
    }

    // ------------------------------------------------------------------ identity

    @Test fun unknownDeviceCannotBeFlashed() {
        val s = flashSetup()
        val ctx = Fixtures.ctx(s.plan, profile, null, s.pkg, Fixtures.approvalsFor(s.plan))
        val report = s.rig.engine.execute(ctx, noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue("device must receive nothing destructive", s.device.destructiveCommands.isEmpty())
    }

    @Test fun mismatchedProductCannotBeFlashed() {
        val s = flashSetup()
        s.device.vars["product"] = "differentphone" // device identity changes after verification
        val report = s.rig.engine.execute(s.ctx(), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        val codes = report.outcomes.first().violations.map { it.code }
        assertTrue(codes.toString(), ViolationCode.PRODUCT_MISMATCH in codes && ViolationCode.IDENTITY_CHANGED in codes)
        assertTrue(s.device.destructiveCommands.isEmpty())
    }

    // ------------------------------------------------------------------ the bundled OnePlus Nord 4 profile (fastboot product 'pineapple') and auto-identification

    private fun nord4Profile() = DeviceProfileParser.parse(findProfilesDir().resolve("oneplus-nord-4-cph2661.profile").readText())

    private fun findProfilesDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            File(dir, "profiles").takeIf { it.isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        error("profiles/ directory not found above ${System.getProperty("user.dir")}")
    }

    private fun nord4Device() = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("product" to "pineapple", "variant" to "CPH2661"))

    @Test fun shippedNord4ProfileIsVerifiedMatchesOnlyPineappleAndGrantsOnlyTheFourNamedCriticalPartitions() {
        val p = nord4Profile()
        assertEquals("CPH2661 / CPH2663", p.model)
        assertTrue("Global/EU Nord 4 model CPH2663 must be accepted for sideload", "CPH2663" in p.acceptedSideloadDevices)
        assertTrue("India Nord 4 model CPH2661 must be accepted for sideload", "CPH2661" in p.acceptedSideloadDevices)
        assertEquals("exact product only, no aliases", setOf("pineapple"), p.fastbootProducts)
        assertEquals("FastbootD alone may also report the unit's Android device name", setOf("OP5E93L1", "ossi"), p.fastbootdProducts)
        assertTrue(p.isVerified)
        assertTrue("a verified profile must carry its evidence", !p.evidence.isNullOrBlank())
        assertTrue(p.allowChunkedDownload && p.allowSideload)
        assertTrue("boot" in p.flashAllowlist && "super" in p.flashAllowlist && "system_a" in p.flashAllowlist)
        // Critical partitions are open only by exact name: the radio image (phase 3) and the user-data wipe. Nothing else.
        assertEquals(setOf("modem_a", "modem_b", "userdata", "metadata"), p.criticalPermitted)
        assertTrue(
            "every critical partition on the flash allowlist must be explicitly permitted: ${p.flashAllowlist}",
            p.flashAllowlist.filter { PartitionClasses.isCritical(it) }.all { it in p.criticalPermitted },
        )
        assertTrue("only the radio image may be flashed from the critical set", p.flashAllowlist.filter { PartitionClasses.isCritical(it) }.toSet() == setOf("modem_a", "modem_b"))
        assertEquals(setOf("cache", "userdata", "metadata"), p.eraseAllowlist)
        val blocked = listOf(
            "abl", "xbl", "xbl_config", "tz", "hyp", "aop", "devcfg", "keymaster", "imagefv", "uefisecapp", "qupfw", "shrm", "cpucp",
            "featenabler", "uefi", "persist", "modemst1", "modemst2", "fsg", "fsc", "efs", "devinfo", "misc", "frp", "engineering_cdt", "oplusstanvbk", "oplus_sec", "splash",
        )
        for (b in blocked) {
            assertTrue("$b must stay blocked", p.flashAllowlist.none { PartitionClasses.base(it) == b } && p.eraseAllowlist.none { PartitionClasses.base(it) == b })
        }
        assertTrue("the owner enabled unlock for the bundled profile (it stays confirmation-gated)", p.allowUnlock)
        assertTrue("the owner enabled slot changes for the bundled profile (they stay gated)", p.allowSlotChange)
        assertFalse("another variant's OTA code must not be accepted", "OP5D5BL1" in p.acceptedSideloadDevices)
    }

    private fun nord4Eval(step: OperationStep, live: com.example.otgfastbootflasher.core.device.DeviceSnapshot, approvals: (OperationPlan) -> Approvals): SafetyDecision {
        val profile = nord4Profile()
        val plan = OperationPlan.create(listOf(step), "nord4", null)
        val ctx = Fixtures.ctx(plan, profile, Fixtures.verifiedFor(profile, live), null, approvals(plan))
        return SafetyPolicy.standard().evaluate(step, ctx, LiveState(live, live.sessionId, true))
    }

    private fun refusedCodes(d: SafetyDecision) = (d as SafetyDecision.Refused).violations.map { it.code }

    @Test fun nord4UnlockIsEnabledButStillRefusedWithoutConfirmationsOrWhenAlreadyUnlocked() {
        val locked = Fixtures.snapshot(product = "pineapple", variant = "CPH2661", unlocked = false)
        val unlocked = Fixtures.snapshot(product = "pineapple", variant = "CPH2661", unlocked = true)
        val confirmed = { p: OperationPlan -> Approvals(confirmedPlanHash = p.hash, unlockBackupConfirmed = true, unlockConfirmedForProduct = "pineapple") }
        assertEquals(SafetyDecision.Allowed, nord4Eval(OperationStep.Unlock, locked, confirmed))
        // The phone in this project is already unlocked: the permission changes nothing there.
        assertTrue(ViolationCode.ALREADY_UNLOCKED in refusedCodes(nord4Eval(OperationStep.Unlock, unlocked, confirmed)))
        val noConfirm = nord4Eval(OperationStep.Unlock, locked) { Approvals(confirmedPlanHash = it.hash) }
        assertTrue(ViolationCode.UNLOCK_NOT_CONFIRMED in refusedCodes(noConfirm))
        val wrongDevice = nord4Eval(OperationStep.Unlock, locked) { Approvals(confirmedPlanHash = it.hash, unlockBackupConfirmed = true, unlockConfirmedForProduct = "other") }
        assertTrue(ViolationCode.UNLOCK_NOT_CONFIRMED in refusedCodes(wrongDevice))
    }

    @Test fun nord4SlotChangeIsEnabledButOnlyForARealSlot() {
        val live = Fixtures.snapshot(product = "pineapple", variant = "CPH2661")
        val plain = { p: OperationPlan -> Approvals(confirmedPlanHash = p.hash) }
        assertEquals(SafetyDecision.Allowed, nord4Eval(OperationStep.SetActiveSlot("b"), live, plain))
        assertTrue(ViolationCode.SLOT_INVALID in refusedCodes(nord4Eval(OperationStep.SetActiveSlot("c"), live, plain)))
    }

    private fun nord4FastbootdSnapshot(product: String, mode: com.example.otgfastbootflasher.core.device.DeviceMode) =
        Fixtures.snapshot(product = product, variant = "NA", mode = mode)

    @Test fun nord4FastbootdReportingItsAndroidDeviceNameIsVerifiedButOnlyInFastbootd() {
        // Seen on the owner's phone: bootloader says 'pineapple', userspace FastbootD says 'OP5E93L1' (variant 'NA').
        val p = nord4Profile()
        val fastbootd = nord4FastbootdSnapshot("OP5E93L1", com.example.otgfastbootflasher.core.device.DeviceMode.FASTBOOTD)
        assertTrue(IdentityVerifier.verify(fastbootd, p) is IdentityVerdict.Verified)
        val bootloader = nord4FastbootdSnapshot("OP5E93L1", com.example.otgfastbootflasher.core.device.DeviceMode.FASTBOOT_BOOTLOADER)
        assertTrue("the Android name must not be accepted by the bootloader", IdentityVerifier.verify(bootloader, p) !is IdentityVerdict.Verified)
        val bootloaderReal = nord4FastbootdSnapshot("pineapple", com.example.otgfastbootflasher.core.device.DeviceMode.FASTBOOT_BOOTLOADER)
        assertTrue(IdentityVerifier.verify(bootloaderReal, p) is IdentityVerdict.Verified)
        val fastbootdReal = nord4FastbootdSnapshot("pineapple", com.example.otgfastbootflasher.core.device.DeviceMode.FASTBOOTD)
        assertTrue(IdentityVerifier.verify(fastbootdReal, p) is IdentityVerdict.Verified)
    }

    @Test fun nord4StockRecoveryFastbootdNameOssiIsVerifiedOnlyInFastbootd() {
        // Seen on the owner's phone after the stock boot images were flashed: userspace FastbootD of the stock recovery says 'ossi'.
        val p = nord4Profile()
        assertTrue(IdentityVerifier.verify(nord4FastbootdSnapshot("ossi", com.example.otgfastbootflasher.core.device.DeviceMode.FASTBOOTD), p) is IdentityVerdict.Verified)
        assertTrue("the bootloader must still say pineapple", IdentityVerifier.verify(nord4FastbootdSnapshot("ossi", com.example.otgfastbootflasher.core.device.DeviceMode.FASTBOOT_BOOTLOADER), p) !is IdentityVerdict.Verified)
    }

    @Test fun nord4FastbootdStillRejectsAnotherVariantsCodeAndUnknownNames() {
        val p = nord4Profile()
        for (other in listOf("OP5D5BL1", "pineapple2", "OP5E93L2", "avalon", "ossi2", "Ossi ")) {
            val s = nord4FastbootdSnapshot(other, com.example.otgfastbootflasher.core.device.DeviceMode.FASTBOOTD)
            assertTrue("$other must not verify", IdentityVerifier.verify(s, p) !is IdentityVerdict.Verified)
        }
    }

    @Test fun nord4ReportingPineappleIsRecognisedAndVerifiedWithoutImportingAnything() {
        val rig = Fixtures.rig(nord4Device())
        val snap = rig.reader.read(1)
        assertEquals("pineapple", snap.product)
        val verdict = IdentityVerifier.verify(snap, nord4Profile())
        assertTrue("Expected Verified, got $verdict", verdict is IdentityVerdict.Verified)
        // The app's automatic selection picks exactly this bundled profile.
        val chosen = ProfileMatcher.choose(ProfileMatcher.forFastbootProduct(listOf(nord4Profile()), snap.product), null)
        assertEquals("oneplus-nord-4-cph2661", chosen?.id)
    }

    @Test fun anUnknownPhoneGetsNoProfileAndIsNeverVerifiedOrGivenFlashRights() {
        val device = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("product" to "otherphone"))
        val rig = Fixtures.rig(device)
        val snap = rig.reader.read(1)
        assertTrue(ProfileMatcher.forFastbootProduct(listOf(nord4Profile()), snap.product).isEmpty())
        val verdict = IdentityVerifier.verify(snap, null)
        assertTrue(verdict is IdentityVerdict.NotVerified)
        assertTrue((verdict as IdentityVerdict.NotVerified).violations.any { it.code == ViolationCode.NO_PROFILE })
        val pkg = Fixtures.pkg()
        val plan = Fixtures.flashPlan(pkg)
        val forged = Fixtures.verifiedFor(Fixtures.profile(products = "otherphone"), snap)
        val report = rig.engine.execute(Fixtures.ctx(plan, null, forged, pkg, Fixtures.approvalsFor(plan, product = "otherphone")), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(device.destructiveCommands.isEmpty())
    }

    @Test fun aPhoneReportingAnyOtherFastbootProductDoesNotMatchTheNord4FastbootProfile() {
        val device = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("product" to "avalon"))
        val rig = Fixtures.rig(device)
        val verdict = IdentityVerifier.verify(rig.reader.read(1), nord4Profile())
        val mismatch = (verdict as IdentityVerdict.NotVerified).violations.first { it.code == ViolationCode.PRODUCT_MISMATCH }
        assertEquals("pineapple", mismatch.expected)
        assertEquals("avalon", mismatch.detected)
    }

    @Test fun unverifiedProfileBlocksFlashEraseAndUnlockEvenWithAForgedVerifiedIdentity() {
        val device = nord4Device()
        val rig = Fixtures.rig(device)
        val p = Fixtures.profile(verified = false, products = "pineapple", flash = "", erase = "")
        val pkg = Fixtures.pkg()
        // Even a (hypothetically) forged "verified" identity cannot get past the policy, which re-reads the device.
        val forged = Fixtures.verifiedFor(p, rig.reader.read(device.sessionId))
        val flash = Fixtures.flashPlan(pkg)
        val erase = OperationPlan.create(listOf(OperationStep.Erase("cache")), p.id, null)
        val unlock = OperationPlan.create(listOf(OperationStep.Unlock), p.id, null)
        val approvalsFor = { plan: OperationPlan ->
            Approvals(plan.hash, setOf("cache"), true, "pineapple", "pineapple", setOf("boot"))
        }
        for (plan in listOf(flash, erase, unlock)) {
            val report = rig.engine.execute(Fixtures.ctx(plan, p, forged, pkg, approvalsFor(plan)), noCancel())
            assertEquals(plan.describe().toString(), OverallStatus.BLOCKED, report.overall)
            val codes = report.outcomes.first().violations.map { it.code }
            assertTrue(codes.toString(), ViolationCode.PROFILE_UNVERIFIED in codes)
            rig.engine.reset()
        }
        assertTrue("nothing destructive may reach the phone: ${device.commands}", device.destructiveCommands.isEmpty())
    }

    @Test fun nord4ProfileBlocksBootChainFlashAndMiscEraseEvenForAVerifiedMatchingPhone() {
        val device = nord4Device()
        val rig = Fixtures.rig(device)
        val p = nord4Profile()
        val pkg = Fixtures.pkg()
        val verified = Fixtures.verify(rig, p)
        val plans = listOf(
            Fixtures.flashPlan(pkg, partition = "modem"), // not the slotted name the profile permits
            Fixtures.flashPlan(pkg, partition = "userdata"),
            Fixtures.flashPlan(pkg, partition = "abl_a"),
            Fixtures.flashPlan(pkg, partition = "xbl_a"),
            Fixtures.flashPlan(pkg, partition = "tz_a"),
            Fixtures.flashPlan(pkg, partition = "persist"),
            Fixtures.flashPlan(pkg, partition = "modemst1"),
            OperationPlan.create(listOf(OperationStep.Erase("misc")), p.id, null),
            OperationPlan.create(listOf(OperationStep.Erase("persist")), p.id, null),
        )
        for (plan in plans) {
            val approvals = Approvals(plan.hash, setOf("misc", "userdata", "modem", "persist"), true, "pineapple", "pineapple", setOf("modem", "userdata", "abl_a", "xbl_a", "tz_a", "persist", "modemst1"), dataWipeBackupConfirmed = true)
            val report = rig.engine.execute(Fixtures.ctx(plan, p, verified, pkg, approvals), noCancel())
            assertEquals(plan.describe().toString(), OverallStatus.BLOCKED, report.overall)
            rig.engine.reset()
        }
        assertTrue("nothing destructive may reach the phone: ${device.commands}", device.destructiveCommands.isEmpty())
    }

    @Test fun nord4UnlockOnAnAlreadyUnlockedPhoneIsBlockedAndNothingIsSent() {
        val device = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + mapOf("product" to "pineapple", "variant" to "CPH2661", "unlocked" to "yes"))
        val rig = Fixtures.rig(device)
        val p = nord4Profile()
        val verified = Fixtures.verify(rig, p)
        val plan = OperationPlan.create(listOf(OperationStep.Unlock), p.id, null)
        val approvals = Approvals(confirmedPlanHash = plan.hash, unlockBackupConfirmed = true, unlockConfirmedForProduct = "pineapple")
        val report = rig.engine.execute(Fixtures.ctx(plan, p, verified, null, approvals), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue("nothing destructive may reach the phone: ${device.commands}", device.destructiveCommands.isEmpty())
    }

    @Test fun nord4ProfileAllowsAnApprovedBootImageFlashOnAMatchingPhone() {
        val device = nord4Device()
        val rig = Fixtures.rig(device)
        val p = nord4Profile()
        val pkg = Fixtures.pkg()
        val verified = Fixtures.verify(rig, p)
        val plan = Fixtures.flashPlan(pkg)
        val report = rig.engine.execute(Fixtures.ctx(plan, p, verified, pkg, Fixtures.approvalsFor(plan, product = "pineapple")), noCancel())
        assertEquals(report.outcomes.toString(), OverallStatus.SUCCEEDED, report.overall)
    }

    @Test fun theLogNamesThePartitionImageDeviceStateAndTimingOfEveryStep() {
        val log = com.example.otgfastbootflasher.core.logging.OperationLog()
        val device = nord4Device()
        val rig = Fixtures.rig(device, log = log)
        val p = nord4Profile()
        val pkg = Fixtures.pkg()
        val verified = Fixtures.verify(rig, p)
        val plan = Fixtures.flashPlan(pkg)
        rig.engine.execute(Fixtures.ctx(plan, p, verified, pkg, Fixtures.approvalsFor(plan, product = "pineapple")), noCancel())
        val text = log.snapshot().joinToString("\n") { it.text }
        assertTrue(text, text.contains("FLASH boot.img") && text.contains("-> partition 'boot'"))
        assertTrue(text, text.contains("Device before the run: mode=FASTBOOT_BOOTLOADER, product=pineapple"))
        assertTrue(text, text.contains("active slot=") && text.contains("bootloader unlocked="))
        assertTrue(text, Regex("Step 1 \\(flash\\): SUCCEEDED .* \\[\\d+ ms\\]").containsMatchIn(text))
    }

    @Test fun nord4ReadOnlyDiagnosticsStillWork() {
        val rig = Fixtures.rig(nord4Device())
        val snap = rig.reader.read(1, includeAllVars = true)
        assertEquals("pineapple", snap.product)
        assertTrue(snap.consistent)
    }

    /** Product names belong in profiles (data a person can read and edit), never in the engine's code. */
    @Test fun noCoreSourceFileHardcodesAProductName() {
        val root = findProfilesDir().parentFile
        val offenders = File(root, "core/src/main").walkTopDown().filter { it.isFile }
            .filter { f -> listOf("pineapple", "avalon").any { f.readText().contains(it, ignoreCase = true) } }.toList()
        // FirmwareManifest.kt only uses a codename inside a format-example comment.
        val real = offenders.filter { it.name != "FirmwareManifest.kt" }
        assertTrue("core sources must not mention a device product: $real", real.isEmpty())
    }

    // ------------------------------------------------------------------ erase

    private fun eraseRun(partition: String, p: com.example.otgfastbootflasher.core.device.DeviceProfile, confirm: Set<String>): Pair<OperationReport, FakeFastbootDevice> {
        val rig = Fixtures.rig()
        val verified = Fixtures.verify(rig, p)
        val plan = OperationPlan.create(listOf(OperationStep.Erase(partition)), p.id, null)
        val ctx = Fixtures.ctx(plan, p, verified, null, Approvals(confirmedPlanHash = plan.hash, eraseConfirmedPartitions = confirm))
        return rig.engine.execute(ctx, noCancel()) to rig.device
    }

    @Test fun unknownPartitionCannotBeErased() {
        val (report, device) = eraseRun("mystery", profile, setOf("mystery"))
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(device.destructiveCommands.isEmpty())
    }

    @Test fun userdataCannotBeErasedAsATroubleshootingStep() {
        val (report, device) = eraseRun("userdata", Fixtures.profile(erase = "userdata"), setOf("userdata"))
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(device.destructiveCommands.isEmpty())
    }

    @Test fun allowedConfirmedEraseIsSentAndReportedOnlyAfterOkay() {
        val (report, device) = eraseRun("cache", profile, setOf("cache"))
        assertEquals(OverallStatus.SUCCEEDED, report.overall)
        assertEquals(listOf("erase:cache"), device.destructiveCommands)
    }

    // ------------------------------------------------------------------ unlock

    private fun unlockRun(device: FakeFastbootDevice = FakeFastbootDevice(), approvals: (OperationPlan) -> Approvals): Pair<OperationReport, FakeFastbootDevice> {
        val p = Fixtures.profile(allowUnlock = true)
        val rig = Fixtures.rig(device)
        val verified = Fixtures.verify(rig, p)
        val plan = OperationPlan.create(listOf(OperationStep.Unlock), p.id, null)
        return rig.engine.execute(Fixtures.ctx(plan, p, verified, null, approvals(plan)), noCancel()) to rig.device
    }

    @Test fun unlockCannotOccurWithoutExplicitConfirmation() {
        val (report, device) = unlockRun { Approvals(confirmedPlanHash = it.hash) }
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertFalse(device.commands.contains("flashing unlock"))
    }

    @Test fun confirmedUnlockSucceedsOnlyWhenTheDeviceThenReportsUnlocked() {
        val (ok, d1) = unlockRun { Approvals(confirmedPlanHash = it.hash, unlockBackupConfirmed = true, unlockConfirmedForProduct = Fixtures.PRODUCT) }
        assertEquals(ok.outcomes.toString(), OverallStatus.SUCCEEDED, ok.overall)
        assertTrue(d1.commands.contains("flashing unlock"))

        val noEffect = FakeFastbootDevice().apply { unlockDoesNotTakeEffect = true }
        val (r2, _) = unlockRun(noEffect) { Approvals(confirmedPlanHash = it.hash, unlockBackupConfirmed = true, unlockConfirmedForProduct = Fixtures.PRODUCT) }
        assertEquals("OKAY alone is not proof of an unlock", OverallStatus.UNCONFIRMED, r2.overall)
    }

    // ------------------------------------------------------------------ firmware integrity

    @Test fun corruptedFirmwareArchiveCannotBeFlashed() {
        val boot = ByteArray(4096) { (it * 31).toByte() }
        val z = ZipBuilder.build(tmp.root, "bad.zip", listOf("boot.img" to boot))
        ZipBuilder.corruptData(z, boot.copyOfRange(100, 200))
        val pkg = FirmwareLoader.loadZip(z)
        assertTrue(pkg.hasBlockingProblems)
        val rig = Fixtures.rig()
        val verified = Fixtures.verify(rig, profile)
        val plan = Fixtures.flashPlan(pkg) // image hash unavailable -> placeholder hash
        val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, Fixtures.approvalsFor(plan)), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(rig.device.destructiveCommands.isEmpty())
    }

    @Test fun truncatedArchiveCannotBeFlashed() {
        val z = ZipBuilder.build(tmp.root, "t.zip", listOf("boot.img" to ByteArray(4096) { it.toByte() }))
        ZipBuilder.truncate(z, 30)
        val pkg = FirmwareLoader.loadZip(z)
        assertTrue(pkg.images.isEmpty())
        // There is nothing to put in a flash plan; a hand-built plan is still refused by the policy.
        val rig = Fixtures.rig()
        val verified = Fixtures.verify(rig, profile)
        val plan = OperationPlan.create(listOf(OperationStep.Flash("boot", "boot.img", 4096, "a".repeat(64))), "test-device", pkg.label)
        val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, Fixtures.approvalsFor(plan)), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(rig.device.destructiveCommands.isEmpty())
    }

    @Test fun imageThatChangesAfterPlanningIsCaughtByTheEngineBeforeAnythingIsSent() {
        val img = Fixtures.image("boot.img")
        val pkg = Fixtures.pkg(listOf(img))
        val rig = Fixtures.rig()
        val verified = Fixtures.verify(rig, profile)
        val plan = Fixtures.flashPlan(pkg)
        img.bytes[10] = (img.bytes[10].toInt() xor 0xFF).toByte() // file modified after hashing
        val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, Fixtures.approvalsFor(plan)), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(report.outcomes.first().violations.any { it.code == ViolationCode.IMAGE_CHANGED })
        assertTrue("not even the download may start", rig.device.destructiveCommands.isEmpty())
    }

    @Test fun checksumMismatchBlocksExecutionAndMissingChecksumBlocksWhenRequired() {
        val strict = SafetyPolicy.standard() // requireTrustedChecksum = true
        val s = flashSetup(policy = strict)
        val mismatch = s.rig.engine.execute(s.ctx(checksum = ChecksumState.MISMATCH), noCancel())
        assertEquals(OverallStatus.BLOCKED, mismatch.overall)
        assertTrue(mismatch.outcomes.first().violations.any { it.code == ViolationCode.CHECKSUM_MISMATCH })
        s.rig.engine.reset()
        val missing = s.rig.engine.execute(s.ctx(checksum = ChecksumState.NOT_PROVIDED), noCancel())
        assertEquals(OverallStatus.BLOCKED, missing.overall)
        assertTrue(missing.outcomes.first().violations.any { it.code == ViolationCode.CHECKSUM_REQUIRED })
        assertTrue(s.device.destructiveCommands.isEmpty())
    }

    // ------------------------------------------------------------------ disconnects, failures, success reporting

    private fun twoFlashSetup(device: FakeFastbootDevice): Triple<Fixtures.Rig, OperationPlan, SafetyContextHolder> {
        val rig = Fixtures.rig(device)
        val p = Fixtures.profile(flash = "boot, vendor_boot")
        val pkg = Fixtures.pkg(listOf(Fixtures.image("boot.img"), Fixtures.image("vendor_boot.img", 2048, 5)))
        val verified = Fixtures.verify(rig, p)
        val steps = listOf("boot" to "boot.img", "vendor_boot" to "vendor_boot.img").map { (part, name) ->
            val i = pkg.image(name)!!
            OperationStep.Flash(part, name, i.size, i.sha256!!)
        }
        val plan = OperationPlan.create(steps, p.id, pkg.label)
        return Triple(rig, plan, SafetyContextHolder(Fixtures.ctx(plan, p, verified, pkg, Fixtures.approvalsFor(plan, setOf("boot", "vendor_boot")))))
    }

    private class SafetyContextHolder(val ctx: com.example.otgfastbootflasher.core.safety.SafetyContext)

    @Test fun disconnectDuringDownloadStopsTheSequenceAndNothingIsFlashed() {
        val device = FakeFastbootDevice().apply { disconnectAfterDownload = true }
        val (rig, _, h) = twoFlashSetup(device)
        val report = rig.engine.execute(h.ctx, noCancel())
        assertEquals(listOf(StepStatus.FAILED, StepStatus.SKIPPED), report.outcomes.map { it.status })
        assertTrue(report.requiresReconnect)
        assertTrue(device.flashed.isEmpty())
        assertEquals(OverallStatus.FAILED, report.overall)
        assertEquals(1, device.commands.count { it.startsWith("download:") })
    }

    @Test fun disconnectAfterTheFlashCommandIsUnconfirmedNeverSuccess() {
        val device = FakeFastbootDevice().apply { disconnectOnCommandPrefix = "flash:" }
        val (rig, _, h) = twoFlashSetup(device)
        val report = rig.engine.execute(h.ctx, noCancel())
        assertEquals(listOf(StepStatus.UNCONFIRMED, StepStatus.SKIPPED), report.outcomes.map { it.status })
        assertEquals(OverallStatus.UNCONFIRMED, report.overall)
        assertTrue(report.requiresReconnect)
        assertEquals("the second image must not be started", 1, device.commands.count { it.startsWith("download:") })
    }

    @Test fun deviceFailureIsReportedAsFailureAndStopsTheSequence() {
        val device = FakeFastbootDevice().apply { failFlash = "remote: not allowed in locked state" }
        val (rig, _, h) = twoFlashSetup(device)
        val report = rig.engine.execute(h.ctx, noCancel())
        assertEquals(listOf(StepStatus.FAILED, StepStatus.SKIPPED), report.outcomes.map { it.status })
        assertEquals(OverallStatus.FAILED, report.overall)
        assertTrue(report.outcomes.first().message.contains("not allowed in locked state"))
        assertEquals(OperationState.FAILED, rig.engine.state)
    }

    @Test fun malformedResponseAfterTheCommandIsUnconfirmed() {
        val device = FakeFastbootDevice().apply { garbageForCommandPrefix = "flash:" }
        val (rig, _, h) = twoFlashSetup(device)
        val report = rig.engine.execute(h.ctx, noCancel())
        assertEquals(StepStatus.UNCONFIRMED, report.outcomes.first().status)
    }

    @Test fun silenceAfterTheFlashCommandIsUnconfirmed() {
        val device = FakeFastbootDevice().apply { silentForCommandPrefix = "flash:" }
        val (rig, _, h) = twoFlashSetup(device)
        val report = rig.engine.execute(h.ctx, noCancel())
        assertEquals(StepStatus.UNCONFIRMED, report.outcomes.first().status)
        assertTrue(report.outcomes.drop(1).all { it.status == StepStatus.SKIPPED })
    }

    @Test fun deviceThatChangesIdentityDuringTheOperationIsNotReportedAsSuccess() {
        val device = FakeFastbootDevice().apply { flipProductAfter = 4; flipProductTo = "swapped" }
        val s = flashSetup(device)
        val report = s.rig.engine.execute(s.ctx(), noCancel())
        assertEquals(StepStatus.UNCONFIRMED, report.outcomes.single().status)
    }

    @Test fun overallSuccessRequiresEveryStepToSucceed() {
        fun outcome(s: StepStatus) = StepOutcome(OperationStep.Erase("cache"), s, "")
        fun report(vararg s: StepStatus) = OperationReport("id", "h", s.map { outcome(it) }, 0, 0, false)
        assertEquals(OverallStatus.SUCCEEDED, report(StepStatus.SUCCEEDED, StepStatus.SUCCEEDED).overall)
        for (bad in listOf(StepStatus.FAILED, StepStatus.BLOCKED, StepStatus.CANCELLED, StepStatus.UNCONFIRMED, StepStatus.SKIPPED)) {
            assertTrue("$bad must not yield SUCCEEDED", report(StepStatus.SUCCEEDED, bad).overall != OverallStatus.SUCCEEDED)
        }
        assertEquals("an empty report is not a success", OverallStatus.FAILED, report().overall)
    }

    // ------------------------------------------------------------------ revalidation

    @Test fun reconnectionAfterVerificationRequiresNewVerification() {
        val s = flashSetup()
        s.device.sessionId = 2 // cable replugged / device rebooted: new session
        val report = s.rig.engine.execute(s.ctx(), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(report.outcomes.first().violations.any { it.code == ViolationCode.SESSION_CHANGED })
        assertTrue(s.device.destructiveCommands.isEmpty())
        // After a fresh verification in the new session it works.
        s.rig.engine.reset()
        val reverified = Fixtures.verify(s.rig, profile)
        val ok = s.rig.engine.execute(Fixtures.ctx(s.plan, profile, reverified, s.pkg, Fixtures.approvalsFor(s.plan)), noCancel())
        assertEquals(OverallStatus.SUCCEEDED, ok.overall)
    }

    @Test fun modeChangeAfterVerificationRequiresNewVerification() {
        val s = flashSetup()
        s.device.vars["is-userspace"] = "yes" // bootloader -> fastbootd
        val report = s.rig.engine.execute(s.ctx(), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(s.device.destructiveCommands.isEmpty())
    }

    @Test fun afterARebootStepTheOldVerificationIsUseless() {
        val rig = Fixtures.rig()
        val verified = Fixtures.verify(rig, profile)
        val reboot = OperationPlan.create(listOf(OperationStep.Reboot(RebootTarget.BOOTLOADER)), profile.id, null)
        val r = rig.engine.execute(Fixtures.ctx(reboot, profile, verified, null, Approvals(confirmedPlanHash = reboot.hash)), noCancel())
        assertEquals(r.outcomes.toString(), OverallStatus.SUCCEEDED, r.overall)
        assertTrue("the device left the bus", !rig.device.isConnected)
        // The phone comes back as a new session; the stale identity must not carry over.
        val rig2 = Fixtures.rig(FakeFastbootDevice().apply { sessionId = 2 })
        val pkg = Fixtures.pkg()
        val plan = Fixtures.flashPlan(pkg)
        val report = rig2.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, Fixtures.approvalsFor(plan)), noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(rig2.device.destructiveCommands.isEmpty())
    }

    // ------------------------------------------------------------------ plans

    @Test fun invalidPlansAreNeverExecuted() {
        val rig = Fixtures.rig()
        val verified = Fixtures.verify(rig, profile)
        val pkg = Fixtures.pkg()
        val img = pkg.image("boot.img")!!
        val flash = OperationStep.Flash("boot", "boot.img", img.size, img.sha256!!)
        val invalid = listOf(
            OperationPlan.create(emptyList(), profile.id, null),
            OperationPlan.create(listOf(flash, OperationStep.Erase("cache")), profile.id, null),
            OperationPlan.create(listOf(OperationStep.Unlock, OperationStep.SetActiveSlot("b")), profile.id, null),
            OperationPlan.create(listOf(flash, flash), profile.id, null),
            OperationPlan.create(listOf(OperationStep.Reboot(RebootTarget.NORMAL), flash), profile.id, null),
            OperationPlan.create(listOf(OperationStep.Flash("boot", "boot.img", 0, "x")), profile.id, null),
        )
        for (plan in invalid) {
            assertFalse(plan.problems.isEmpty())
            val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, Approvals(confirmedPlanHash = plan.hash, manualTargetProduct = Fixtures.PRODUCT, manualPartitions = setOf("boot"), eraseConfirmedPartitions = setOf("cache"))), noCancel())
            assertEquals(plan.describe().toString(), OverallStatus.BLOCKED, report.overall)
            rig.engine.reset()
        }
        assertTrue(rig.device.destructiveCommands.isEmpty())
    }

    @Test fun confirmationIsBoundToTheExactPlan() {
        val s = flashSetup()
        val other = OperationPlan.create(s.plan.steps + OperationStep.Reboot(RebootTarget.NORMAL), "test-device", s.pkg.label)
        assertTrue(s.plan.hash != other.hash)
        val ctx = Fixtures.ctx(other, profile, s.verified, s.pkg, Fixtures.approvalsFor(s.plan)) // approval was for the plan WITHOUT the reboot
        val report = s.rig.engine.execute(ctx, noCancel())
        assertEquals(OverallStatus.BLOCKED, report.overall)
        assertTrue(s.device.destructiveCommands.isEmpty())
    }

    // ------------------------------------------------------------------ cancellation

    @Test fun cancellingBeforeAStepSendsNothing() {
        val s = flashSetup()
        val report = s.rig.engine.execute(s.ctx(), CancelSignal { true })
        assertEquals(OverallStatus.CANCELLED, report.overall)
        assertTrue(s.device.destructiveCommands.isEmpty())
    }

    @Test fun cancellingDuringTheDownloadNeverIssuesTheFlashCommand() {
        val device = FakeFastbootDevice()
        val rig = Fixtures.rig(device)
        val pkg = Fixtures.pkg(listOf(Fixtures.image("boot.img", size = 200_000)))
        val verified = Fixtures.verify(rig, profile)
        val plan = Fixtures.flashPlan(pkg)
        var calls = 0
        val report = rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, Fixtures.approvalsFor(plan)), CancelSignal { ++calls > 3 })
        assertEquals(OverallStatus.CANCELLED, report.overall)
        assertTrue(report.requiresReconnect)
        assertTrue(device.flashed.isEmpty())
        assertTrue(device.commands.none { it.startsWith("flash:") })
    }

    @Test fun cancellationIsReportedAsNoLongerPossibleOnceTheCommandIsSent() {
        val s = flashSetup()
        val flags = mutableListOf<Boolean>()
        s.rig.engine.execute(s.ctx(), noCancel(), object : EngineListener {
            override fun onCancellableChanged(index: Int, cancellable: Boolean) { flags += cancellable }
        })
        assertEquals(listOf(true, false), flags)
    }

    @Test fun progressIsBasedOnRealTransferActivity() {
        val device = FakeFastbootDevice()
        val rig = Fixtures.rig(device)
        val pkg = Fixtures.pkg(listOf(Fixtures.image("boot.img", size = 100_000)))
        val verified = Fixtures.verify(rig, profile)
        val plan = Fixtures.flashPlan(pkg)
        val seen = mutableListOf<Pair<Long, Long>>()
        rig.engine.execute(Fixtures.ctx(plan, profile, verified, pkg, Fixtures.approvalsFor(plan)), noCancel(), object : EngineListener {
            override fun onProgress(index: Int, bytesDone: Long, bytesTotal: Long) { seen += bytesDone to bytesTotal }
        })
        assertTrue(seen.isNotEmpty())
        assertEquals(100_000L, seen.last().first)
        assertTrue(seen.all { it.first <= it.second })
        assertEquals(100_000, device.flashed["boot"]!!.size)
    }

    // ------------------------------------------------------------------ reboot operations

    @Test fun rebootSucceedsOnlyAfterOkayAndTheDeviceLeavingTheBus() {
        val rig = Fixtures.rig()
        val plan = OperationPlan.create(listOf(OperationStep.Reboot(RebootTarget.NORMAL)), null, null)
        val r = rig.engine.execute(Fixtures.ctx(plan, null, null, null, Approvals()), noCancel())
        assertEquals(OverallStatus.SUCCEEDED, r.overall)
        assertEquals(listOf("reboot"), rig.device.commands)
    }

    @Test fun aSuccessfulRebootRequiresReconnectionAndReverification() {
        val rig = Fixtures.rig()
        val plan = OperationPlan.create(listOf(OperationStep.Reboot(RebootTarget.NORMAL)), null, null)
        val r = rig.engine.execute(Fixtures.ctx(plan, null, null, null, Approvals()), noCancel())
        assertEquals(OverallStatus.SUCCEEDED, r.overall)
        assertTrue(r.requiresReconnect)
    }

    @Test fun rebootWhereTheDeviceStaysConnectedIsUnconfirmed() {
        val rig = Fixtures.rig(FakeFastbootDevice().apply { rebootLeavesBusOpen = true })
        val plan = OperationPlan.create(listOf(OperationStep.Reboot(RebootTarget.BOOTLOADER)), null, null)
        assertEquals(OverallStatus.UNCONFIRMED, rig.engine.execute(Fixtures.ctx(plan, null, null, null, Approvals()), noCancel()).overall)
    }

    @Test fun refusedRebootIsAFailure() {
        val rig = Fixtures.rig(FakeFastbootDevice().apply { failReboot = "nope" })
        val plan = OperationPlan.create(listOf(OperationStep.Reboot(RebootTarget.NORMAL)), null, null)
        assertEquals(OverallStatus.FAILED, rig.engine.execute(Fixtures.ctx(plan, null, null, null, Approvals()), noCancel()).overall)
    }

    // ------------------------------------------------------------------ the UI cannot bypass the safety module

    @Test fun safetyPolicyCannotBeSubclassedOrConstructedOutsideItsCompanion() {
        val c = SafetyPolicy::class.java
        assertTrue("SafetyPolicy must be final", java.lang.reflect.Modifier.isFinal(c.modifiers))
        // Kotlin adds a synthetic bridge constructor for the companion; compiled Kotlin/Java source cannot call it.
        assertTrue("no public constructors", c.declaredConstructors.filter { !it.isSynthetic }.none { java.lang.reflect.Modifier.isPublic(it.modifiers) })
    }

    @Test fun verifiedIdentityCannotBeConstructedByCallersOutsideTheModule() {
        val ctor = com.example.otgfastbootflasher.core.safety.VerifiedIdentity::class.java.declaredConstructors
        // Kotlin `internal` constructors are public in bytecode but carry a synthetic marker parameter; the visible
        // compile-time rule is covered by the Kotlin compiler for the app module. Here we make sure there is exactly one.
        assertEquals(1, ctor.size)
    }

    @Test fun engineIsTheOnlyPlaceThatCallsDestructiveClientMethods() {
        val root = findProfilesDir().parentFile
        val pattern = Regex("(flashUnchecked|flashSparseUnchecked|eraseUnchecked|deleteLogicalPartitionUnchecked|createLogicalPartitionUnchecked|resizeLogicalPartitionUnchecked|unlockUnchecked|setActiveSlotUnchecked|downloadUnchecked)\\(")
        val callers = File(root, "core/src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> pattern.containsMatchIn(f.readText()) }
            .map { it.name }.toSet()
        assertEquals(setOf("FastbootClient.kt", "OperationEngine.kt"), callers)
        val appDir = File(root, "app/src")
        if (appDir.isDirectory) {
            val bad = appDir.walkTopDown().filter { it.isFile && it.extension == "kt" }
                .filter { Regex("(flashUnchecked|flashSparseUnchecked|eraseUnchecked|deleteLogicalPartitionUnchecked|createLogicalPartitionUnchecked|resizeLogicalPartitionUnchecked|unlockUnchecked|setActiveSlotUnchecked|downloadUnchecked)").containsMatchIn(it.readText()) }.toList()
            assertTrue("app code must not reference destructive client methods: $bad", bad.isEmpty())
        }
    }

    // ------------------------------------------------------------------ logging

    @Test fun logsAreRedactedAndRecordRefusals() {
        val log = OperationLog(redactor = { com.example.otgfastbootflasher.core.logging.Redactor(listOf("ABC123456789")) })
        val rig = Fixtures.rig(log = log)
        val verified = Fixtures.verify(rig, profile)
        val plan = Fixtures.flashPlan(Fixtures.pkg())
        rig.engine.execute(Fixtures.ctx(plan, profile, verified, Fixtures.pkg(), Approvals()), noCancel())
        val text = log.snapshot().joinToString("\n") { it.text }
        assertTrue(text, text.contains("REFUSED"))
        assertFalse("serial must not appear in clear", text.contains("ABC123456789"))
        assertNotNull(log.snapshot().firstOrNull())
        assertNull(log.snapshot().firstOrNull { it.text.contains("ABC123456789") })
    }

    @Test fun engineStateMachineOnlyAllowsLegalTransitions() {
        val m = OperationStateMachine
        assertTrue(m.canTransition(OperationState.IDLE, OperationState.RUNNING))
        assertFalse(m.canTransition(OperationState.IDLE, OperationState.SUCCEEDED))
        assertFalse(m.canTransition(OperationState.RUNNING, OperationState.RUNNING))
        assertFalse(m.canTransition(OperationState.RUNNING, OperationState.IDLE))
        for (t in listOf(OperationState.SUCCEEDED, OperationState.FAILED, OperationState.BLOCKED, OperationState.CANCELLED, OperationState.UNCONFIRMED)) {
            assertTrue(m.canTransition(OperationState.RUNNING, t))
            assertTrue(m.canTransition(t, OperationState.IDLE))
            assertFalse("terminal state $t cannot jump to SUCCEEDED", m.canTransition(t, OperationState.SUCCEEDED))
            assertFalse(m.canTransition(t, OperationState.RUNNING))
        }
    }
}

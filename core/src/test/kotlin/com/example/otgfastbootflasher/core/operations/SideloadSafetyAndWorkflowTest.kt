package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.adb.AdbClient
import com.example.otgfastbootflasher.core.adb.AdbConnectResult
import com.example.otgfastbootflasher.core.adb.AdbSideloadClient
import com.example.otgfastbootflasher.core.adb.AdbTest
import com.example.otgfastbootflasher.core.adb.RecoveryIdentityReader
import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceProfileParser
import com.example.otgfastbootflasher.core.device.DeviceTransitionCoordinator
import com.example.otgfastbootflasher.core.device.TransitionPhase
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.RecoveryPackage
import com.example.otgfastbootflasher.core.firmware.RecoveryZipLoader
import com.example.otgfastbootflasher.core.safety.Approvals
import com.example.otgfastbootflasher.core.safety.IdentityVerifier
import com.example.otgfastbootflasher.core.safety.RecoveryIdentityVerdict
import com.example.otgfastbootflasher.core.safety.SafetyDecision
import com.example.otgfastbootflasher.core.safety.SideloadApprovals
import com.example.otgfastbootflasher.core.safety.SideloadLiveState
import com.example.otgfastbootflasher.core.safety.SideloadPlan
import com.example.otgfastbootflasher.core.safety.SideloadSafetyConfig
import com.example.otgfastbootflasher.core.safety.SideloadSafetyContext
import com.example.otgfastbootflasher.core.safety.SideloadSafetyPolicy
import com.example.otgfastbootflasher.core.safety.VerifiedRecoveryIdentity
import com.example.otgfastbootflasher.core.safety.ViolationCode
import com.example.otgfastbootflasher.core.testing.FakeAdbDevice
import com.example.otgfastbootflasher.core.testing.FakeFastbootDevice
import com.example.otgfastbootflasher.core.testing.Fixtures
import com.example.otgfastbootflasher.core.testing.ZipBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SideloadSafetyAndWorkflowTest {
    @get:Rule val tmp = TemporaryFolder()

    private val profile: DeviceProfile = Fixtures.profile(allowSideload = true)
    private val lenientPolicy = SideloadSafetyPolicy.standard(SideloadSafetyConfig(requireTrustedChecksum = false))
    private val strictPolicy = SideloadSafetyPolicy.standard(SideloadSafetyConfig(requireTrustedChecksum = true))

    private fun buildRecoveryZip(
        name: String = "rom.zip",
        preDevice: String? = Fixtures.PRODUCT,
        preBuild: String? = null,
    ): RecoveryPackage {
        val meta = buildString {
            append("ota-type=AB\n")
            if (preDevice != null) append("pre-device=$preDevice\n")
            if (preBuild != null) append("pre-build=$preBuild\n")
            append("post-build=testprod-15\n")
        }.toByteArray()
        val payload = "CrAU".toByteArray(Charsets.US_ASCII) + ByteArray(8192) { ((it * 13 + 7) and 0xFF).toByte() }
        val z = ZipBuilder.build(
            tmp.root,
            name,
            listOf(
                "META-INF/com/android/metadata" to meta,
                "META-INF/com/android/otacert" to "cert".toByteArray(),
                "payload.bin" to payload,
            ),
        )
        return RecoveryZipLoader.load(z)
    }

    private class SideloadRig(
        val device: FakeAdbDevice,
        val adbClient: AdbClient,
        val reader: RecoveryIdentityReader,
        val sideloadClient: AdbSideloadClient,
        val engine: SideloadEngine,
    )

    private fun sideloadRig(
        statePrefix: String = "sideload",
        deviceName: String = Fixtures.PRODUCT,
        policy: SideloadSafetyPolicy = lenientPolicy,
        sessionId: Long = 1L,
    ): SideloadRig {
        val props = mutableMapOf(
            "ro.product.device" to deviceName,
            "ro.product.name" to deviceName,
            "ro.product.model" to "TestPhone",
        )
        val dev = FakeAdbDevice(
            props = props,
            authorisedPublicKey = AdbTest.key.encodedPublic(),
            requireAuth = false,
            statePrefix = statePrefix,
        ).also { it.sessionId = sessionId }
        val adbClient = AdbClient(dev, AdbTest.key, AdbClient.Config(readTimeoutMs = 30, userApprovalTimeoutMs = 30))
        assertTrue(adbClient.connect() is AdbConnectResult.Connected)
        val reader = RecoveryIdentityReader(adbClient) { 0L }
        val sideloadClient = AdbSideloadClient(adbClient, AdbSideloadClient.Config(blockSize = 4096, commandTimeoutMs = 30, installTimeoutMs = 30))
        val engine = SideloadEngine(sideloadClient, reader, dev, policy, clock = { 0L })
        return SideloadRig(dev, adbClient, reader, sideloadClient, engine)
    }

    private fun verifyRecovery(rig: SideloadRig, p: DeviceProfile = profile): VerifiedRecoveryIdentity {
        val snap = rig.reader.read(rig.device.sessionId, queryShellProperties = false)
        return (IdentityVerifier.verifyRecovery(snap, p) as RecoveryIdentityVerdict.Verified).identity
    }

    // ------------------------------------------------------------------ end-to-end workflow across Fastboot -> Fastbootd -> Recovery Sideload

    @Test fun fullWorkflowTransitionFromFastbootToFastbootdToRecoveryAndSideloadSucceeds() {
        val coordinator = DeviceTransitionCoordinator { 0L }

        // Phase 1: Connected in Fastboot bootloader
        val fbDevice = FakeFastbootDevice().apply { sessionId = 1 }
        val fbRig = Fixtures.rig(fbDevice)
        val fbVerified1 = Fixtures.verify(fbRig, profile)
        coordinator.beginTransition(DeviceMode.FASTBOOT_BOOTLOADER, RebootTarget.FASTBOOTD, 1, fbVerified1)
        val rebootToFastbootd = OperationPlan.create(listOf(OperationStep.Reboot(RebootTarget.FASTBOOTD)), profile.id, null)
        val r1 = fbRig.engine.execute(Fixtures.ctx(rebootToFastbootd, profile, fbVerified1, null, Approvals(confirmedPlanHash = rebootToFastbootd.hash)), CancelSignal.NEVER)
        assertEquals(OverallStatus.SUCCEEDED, r1.overall)
        assertFalse(fbDevice.isConnected)
        coordinator.onDisconnected(1)
        assertEquals(TransitionPhase.AWAITING_RECONNECT, coordinator.status.phase)

        // Phase 2: Reconnect in Fastbootd (session 2) and reboot to Recovery
        val fbdDevice = FakeFastbootDevice(FakeFastbootDevice.DEFAULT_VARS + ("is-userspace" to "yes")).apply { sessionId = 2 }
        val fbdRig = Fixtures.rig(fbdDevice)
        val fbdSnap = fbdRig.reader.read(2)
        assertEquals(DeviceMode.FASTBOOTD, fbdSnap.mode)
        coordinator.onFastbootConnected(2, fbdSnap)
        assertEquals(TransitionPhase.RECONNECTED_NEEDS_VERIFY, coordinator.status.phase)
        val fbdVerified = Fixtures.verify(fbdRig, profile)
        coordinator.onVerified(2, DeviceMode.FASTBOOTD)
        assertEquals(TransitionPhase.RECONNECTED_VERIFIED, coordinator.status.phase)

        coordinator.beginTransition(DeviceMode.FASTBOOTD, RebootTarget.RECOVERY, 2, fbdVerified)
        val rebootToRecovery = OperationPlan.create(listOf(OperationStep.Reboot(RebootTarget.RECOVERY)), profile.id, null)
        val r2 = fbdRig.engine.execute(Fixtures.ctx(rebootToRecovery, profile, fbdVerified, null, Approvals(confirmedPlanHash = rebootToRecovery.hash)), CancelSignal.NEVER)
        assertEquals(OverallStatus.SUCCEEDED, r2.overall)
        assertEquals(listOf("reboot-recovery"), fbdDevice.commands.filter { it.startsWith("reboot") })
        coordinator.onDisconnected(2)

        // Phase 3: Reconnect in Recovery ADB Sideload (session 3), verify, and sideload ROM ZIP
        val sRig = sideloadRig(statePrefix = "sideload", sessionId = 3)
        val recSnap = sRig.reader.read(3, transitionEvidence = coordinator.status.continuityEvidence, queryShellProperties = false)
        coordinator.onRecoveryConnected(3, recSnap)
        assertEquals(TransitionPhase.RECONNECTED_NEEDS_VERIFY, coordinator.status.phase)

        val recVerdict = IdentityVerifier.verifyRecovery(recSnap, profile)
        assertTrue(recVerdict is RecoveryIdentityVerdict.Verified)
        val recVerified = (recVerdict as RecoveryIdentityVerdict.Verified).identity
        coordinator.onVerified(3, DeviceMode.SIDELOAD)

        val pkg = buildRecoveryZip()
        val plan = SideloadPlan.fromPackage(pkg, profile.id)
        val approvals = SideloadApprovals(confirmedPlanHash = plan.hash, confirmedTargetDevice = Fixtures.PRODUCT)
        val ctx = SideloadSafetyContext(plan, profile, recVerified, pkg, ChecksumState.MATCHED, approvals)

        val report = sRig.engine.execute(ctx, CancelSignal.NEVER, transitionEvidence = coordinator.status.continuityEvidence)
        assertEquals(report.message, OverallStatus.SUCCEEDED, report.status)
        assertTrue(report.requiresReconnect)
        assertArrayEquals(pkg.file.readBytes(), sRig.device.sideloadReassembled)
    }

    // ------------------------------------------------------------------ safety & gating checks (Requirement 5)

    @Test fun blocksSideloadWhenPackageTypeIsFastbootImageArchive() {
        val rig = sideloadRig()
        val verified = verifyRecovery(rig)
        val fastbootZip = ZipBuilder.build(
            tmp.root,
            "fastboot-only.zip",
            listOf("boot.img" to ByteArray(4096) { 1 }, "android-info.txt" to "require board=testprod".toByteArray()),
        )
        val pkg = RecoveryZipLoader.load(fastbootZip)
        val plan = SideloadPlan.fromPackage(pkg, profile.id)
        val ctx = SideloadSafetyContext(
            plan = plan,
            profile = profile,
            verified = verified,
            pkg = pkg,
            checksum = ChecksumState.MATCHED,
            approvals = SideloadApprovals(confirmedPlanHash = plan.hash, confirmedTargetDevice = Fixtures.PRODUCT),
        )
        val report = rig.engine.execute(ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.status)
        assertTrue(report.violations.any { it.code == ViolationCode.INVALID_PACKAGE_TYPE })
        assertTrue("Device must receive no sideload-host service call", rig.device.services.isEmpty())
    }

    @Test fun blocksSideloadWhenPackageCompatibilityEvidenceIsInsufficient() {
        val rig = sideloadRig()
        val verified = verifyRecovery(rig)
        // Build a recovery ZIP that has payload.bin but NO pre-device in metadata
        val pkg = buildRecoveryZip(preDevice = null)
        val plan = SideloadPlan.fromPackage(pkg, profile.id)
        val ctx = SideloadSafetyContext(
            plan = plan,
            profile = profile,
            verified = verified,
            pkg = pkg,
            checksum = ChecksumState.MATCHED,
            approvals = SideloadApprovals(confirmedPlanHash = plan.hash, confirmedTargetDevice = Fixtures.PRODUCT, manualPackageTargetConfirmed = true),
        )
        val report = rig.engine.execute(ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.status)
        assertTrue(report.violations.any { it.code == ViolationCode.INSUFFICIENT_COMPATIBILITY_EVIDENCE })
        assertTrue(rig.device.services.isEmpty())
    }

    @Test fun blocksSideloadWhenPackageTargetMismatchesConnectedDevice() {
        val rig = sideloadRig()
        val verified = verifyRecovery(rig)
        val pkg = buildRecoveryZip(preDevice = "otherdevice")
        val plan = SideloadPlan.fromPackage(pkg, profile.id)
        val ctx = SideloadSafetyContext(
            plan = plan,
            profile = profile,
            verified = verified,
            pkg = pkg,
            checksum = ChecksumState.MATCHED,
            approvals = SideloadApprovals(confirmedPlanHash = plan.hash, confirmedTargetDevice = Fixtures.PRODUCT),
        )
        val report = rig.engine.execute(ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.status)
        assertTrue(report.violations.any { it.code == ViolationCode.FIRMWARE_INCOMPATIBLE })
        assertTrue(rig.device.services.isEmpty())
    }

    @Test fun blocksSideloadWhenIncrementalOtaPreBuildCannotBeVerified() {
        val rig = sideloadRig()
        val verified = verifyRecovery(rig)
        val pkg = buildRecoveryZip(preDevice = Fixtures.PRODUCT, preBuild = "testprod/base/14:user/release-keys")
        val plan = SideloadPlan.fromPackage(pkg, profile.id)
        val ctx = SideloadSafetyContext(
            plan = plan,
            profile = profile,
            verified = verified,
            pkg = pkg,
            checksum = ChecksumState.MATCHED,
            approvals = SideloadApprovals(confirmedPlanHash = plan.hash, confirmedTargetDevice = Fixtures.PRODUCT),
        )
        val report = rig.engine.execute(ctx, CancelSignal.NEVER)
        assertEquals(OverallStatus.BLOCKED, report.status)
        assertTrue(report.violations.any { it.code == ViolationCode.INSUFFICIENT_COMPATIBILITY_EVIDENCE })
        assertTrue(rig.device.services.isEmpty())
    }

    @Test fun blocksSideloadWhenDeviceIsNotInSideloadMode() {
        val rig = sideloadRig(statePrefix = "recovery")
        val snap = rig.reader.read(1, queryShellProperties = false)
        val verdict = IdentityVerifier.verifyRecovery(snap, profile)
        assertTrue(verdict is RecoveryIdentityVerdict.NotVerified)
        assertTrue((verdict as RecoveryIdentityVerdict.NotVerified).violations.any { it.code == ViolationCode.RECOVERY_STATE_INVALID })

        // Even if evaluated directly against SideloadSafetyPolicy, non-sideload state is refused:
        val pkg = buildRecoveryZip()
        val plan = SideloadPlan.fromPackage(pkg, profile.id)
        val decision = lenientPolicy.evaluate(
            SideloadSafetyContext(plan, profile, null, pkg, ChecksumState.MATCHED, SideloadApprovals(plan.hash, Fixtures.PRODUCT)),
            SideloadLiveState(snap, 1, true),
        )
        assertTrue(decision is SafetyDecision.Refused && decision.has(ViolationCode.RECOVERY_STATE_INVALID))
    }

    @Test fun blocksSideloadWhenProfileIsUnverifiedOrDisallowsSideloadAndAllowsVerifiedBundledNord4Profile() {
        val rig = sideloadRig()
        val snap = rig.reader.read(1, queryShellProperties = false)

        val unverifiedProfile = Fixtures.profile(verified = false, allowSideload = true)
        val v1 = IdentityVerifier.verifyRecovery(snap, unverifiedProfile)
        assertTrue(v1 is RecoveryIdentityVerdict.NotVerified && v1.violations.any { it.code == ViolationCode.PROFILE_UNVERIFIED })

        val noSideloadProfile = Fixtures.profile(verified = true, allowSideload = false)
        val v2 = IdentityVerifier.verifyRecovery(snap, noSideloadProfile)
        assertTrue(v2 is RecoveryIdentityVerdict.NotVerified && v2.violations.any { it.code == ViolationCode.SIDELOAD_NOT_PERMITTED })

        // Bundled Nord 4 profile is verified for pineapple (and accepts pineapple, avalon, audi, OP5D5BL1, OP5E93L1)
        val nord4 = DeviceProfileParser.parse(findProfilesDir().resolve("oneplus-nord-4-cph2661.profile").readText())
        val nordRig = sideloadRig(deviceName = "pineapple")
        val nordSnap = nordRig.reader.read(1, queryShellProperties = false)
        val vNord = IdentityVerifier.verifyRecovery(nordSnap, nord4)
        assertTrue("Expected Verified for bundled Nord 4 profile, got $vNord", vNord is RecoveryIdentityVerdict.Verified)
        for (name in listOf("OP5E93L1", "avalon", "audi")) {
            val r = sideloadRig(deviceName = name)
            val v = IdentityVerifier.verifyRecovery(r.reader.read(1, queryShellProperties = false), nord4)
            assertTrue("$name: $v", v is RecoveryIdentityVerdict.Verified)
        }
        // A recovery from another phone, or another variant's OTA code, is not this phone.
        for (name in listOf("someotherphone", "OP5D5BL1")) {
            val r = sideloadRig(deviceName = name)
            val v = IdentityVerifier.verifyRecovery(r.reader.read(1, queryShellProperties = false), nord4)
            assertTrue("$name must not verify: $v", v is RecoveryIdentityVerdict.NotVerified)
        }
    }

    @Test fun blocksSideloadWhenSessionChangedOrZipModifiedOrChecksumMismatched() {
        val rig = sideloadRig(policy = strictPolicy)
        val verified = verifyRecovery(rig)
        val pkg = buildRecoveryZip()
        val plan = SideloadPlan.fromPackage(pkg, profile.id)
        val approvals = SideloadApprovals(confirmedPlanHash = plan.hash, confirmedTargetDevice = Fixtures.PRODUCT)

        // 1. Checksum mismatch blocks
        val rChecksum = rig.engine.execute(
            SideloadSafetyContext(plan, profile, verified, pkg, ChecksumState.MISMATCH, approvals),
            CancelSignal.NEVER,
        )
        assertEquals(OverallStatus.BLOCKED, rChecksum.status)
        assertTrue(rChecksum.violations.any { it.code == ViolationCode.CHECKSUM_MISMATCH })
        rig.engine.reset()

        // 2. Session changed after verification blocks
        rig.device.sessionId = 9
        val rSession = rig.engine.execute(
            SideloadSafetyContext(plan, profile, verified, pkg, ChecksumState.MATCHED, approvals),
            CancelSignal.NEVER,
        )
        assertEquals(OverallStatus.BLOCKED, rSession.status)
        assertTrue(rSession.violations.any { it.code == ViolationCode.SESSION_CHANGED })
        rig.engine.reset()

        // 3. Re-verify on session 9, then modify ZIP on disk after planning -> caught by pre-transfer SHA-256 re-check
        val verified9 = verifyRecovery(rig)
        pkg.file.appendBytes(byteArrayOf(0x01))
        val rChanged = rig.engine.execute(
            SideloadSafetyContext(plan, profile, verified9, pkg, ChecksumState.MATCHED, approvals),
            CancelSignal.NEVER,
        )
        assertEquals(OverallStatus.BLOCKED, rChanged.status)
        assertTrue(rChanged.violations.any { it.code == ViolationCode.IMAGE_CHANGED })
        assertNull(rig.device.sideloadReassembled)
    }

    @Test fun sideloadEngineIsTheOnlyProductionCallerOfSideloadUnchecked() {
        val root = findProfilesDir().parentFile
        val callers = File(root, "core/src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> Regex("sideloadUnchecked\\(").containsMatchIn(f.readText()) }
            .map { it.name }.toSet()
        assertEquals(setOf("AdbSideloadClient.kt", "SideloadEngine.kt"), callers)
        val appDir = File(root, "app/src")
        if (appDir.isDirectory) {
            val bad = appDir.walkTopDown().filter { it.isFile && it.extension == "kt" }
                .filter { Regex("sideloadUnchecked").containsMatchIn(it.readText()) }.toList()
            assertTrue("app code must not reference sideloadUnchecked: $bad", bad.isEmpty())
        }
    }

    private fun findProfilesDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            File(dir, "profiles").takeIf { it.isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        error("profiles/ directory not found")
    }
}

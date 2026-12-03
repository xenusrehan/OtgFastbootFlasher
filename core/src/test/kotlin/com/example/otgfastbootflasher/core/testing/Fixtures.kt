package com.example.otgfastbootflasher.core.testing

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceProfileParser
import com.example.otgfastbootflasher.core.device.DeviceSnapshot
import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import com.example.otgfastbootflasher.core.fastboot.FastbootIdentityReader
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.FirmwareLoader
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage
import com.example.otgfastbootflasher.core.firmware.ImageSource
import com.example.otgfastbootflasher.core.firmware.PackageKind
import com.example.otgfastbootflasher.core.firmware.Sha256
import com.example.otgfastbootflasher.core.operations.EngineConfig
import com.example.otgfastbootflasher.core.operations.OperationEngine
import com.example.otgfastbootflasher.core.operations.OperationPlan
import com.example.otgfastbootflasher.core.operations.OperationStep
import com.example.otgfastbootflasher.core.safety.Approvals
import com.example.otgfastbootflasher.core.safety.IdentityVerdict
import com.example.otgfastbootflasher.core.safety.IdentityVerifier
import com.example.otgfastbootflasher.core.safety.SafetyConfig
import com.example.otgfastbootflasher.core.safety.SafetyContext
import com.example.otgfastbootflasher.core.safety.SafetyPolicy
import com.example.otgfastbootflasher.core.safety.VerifiedIdentity
import java.io.ByteArrayInputStream
import java.io.InputStream

class MemoryImage(override val name: String, val bytes: ByteArray) : ImageSource {
    override val size: Long get() = bytes.size.toLong()
    override fun open(): InputStream = ByteArrayInputStream(bytes)
}

object Fixtures {
    const val PRODUCT = "testprod"

    fun profile(
        verified: Boolean = true,
        products: String = PRODUCT,
        flash: String = "boot, vendor_boot",
        erase: String = "",
        critical: String = "",
        allowUnlock: Boolean = false,
        allowSlot: Boolean = false,
        variants: String = "",
        chunked: Boolean = false,
        allowSideload: Boolean = false,
        sideloadDevices: String = "",
    ): DeviceProfile = DeviceProfileParser.parse(
        """
        profile-format: 1
        id: test-device
        marketing-name: Test Device
        model: T-1
        fastboot-product: $products
        fastboot-variant: $variants
        verification: ${if (verified) "verified" else "unverified"}
        evidence: ${if (verified) "unit-test fixture" else ""}
        flash-allowlist: $flash
        erase-allowlist: $erase
        critical-partitions-permitted: $critical
        allow-unlock: $allowUnlock
        allow-slot-change: $allowSlot
        allow-chunked-download: $chunked
        allow-sideload: $allowSideload
        sideload-devices: $sideloadDevices
        """.trimIndent(),
    )

    fun snapshot(
        product: String? = PRODUCT, variant: String? = "TV1", mode: DeviceMode = DeviceMode.FASTBOOT_BOOTLOADER,
        session: Long = 1, unlocked: Boolean? = false, serial: String? = "ABC123456789", slot: String? = "a",
        slotCount: Int? = 2, maxDl: Long? = 0x10000000L, bl: String? = "BL-1.0", consistent: Boolean = true,
    ) = DeviceSnapshot(mode, product, variant, serial, unlocked, slot, slotCount, maxDl, bl, session, 0L, consistent,
        if (consistent) null else "test inconsistency")

    fun image(name: String = "boot.img", size: Int = 4096, seed: Int = 7) = MemoryImage(name, ByteArray(size) { (it * seed).toByte() })

    fun pkg(
        images: List<MemoryImage> = listOf(image()),
        texts: Map<String, String> = emptyMap(),
    ): FirmwarePackage = FirmwareLoader.loadSources("test-package", PackageKind.DIRECTORY, images, texts)

    fun flashPlan(pkg: FirmwarePackage, partition: String = "boot", imageName: String = "boot.img", reboot: Boolean = false): OperationPlan {
        val img = pkg.image(imageName)!!
        val steps = mutableListOf<OperationStep>(OperationStep.Flash(partition, imageName, img.size, img.sha256 ?: "0".repeat(64)))
        if (reboot) steps += OperationStep.Reboot(com.example.otgfastbootflasher.core.operations.RebootTarget.NORMAL)
        return OperationPlan.create(steps, "test-device", pkg.label)
    }

    /**
     * Builds a VerifiedIdentity directly (bypassing [IdentityVerifier]) so policy tests can model a stale or wrong
     * verification and prove the policy refuses on its own, independently of the verifier.
     */
    fun verifiedFor(profile: DeviceProfile, snap: DeviceSnapshot): VerifiedIdentity = VerifiedIdentity(snap, profile)

    /** Full approvals for a flash plan on a package without a trusted manifest. */
    fun approvalsFor(plan: OperationPlan, partitions: Set<String> = setOf("boot"), product: String? = PRODUCT) =
        Approvals(confirmedPlanHash = plan.hash, manualTargetProduct = product, manualPartitions = partitions)

    fun ctx(
        plan: OperationPlan, profile: DeviceProfile?, verified: VerifiedIdentity?, pkg: FirmwarePackage?,
        approvals: Approvals, checksum: ChecksumState = ChecksumState.MATCHED,
    ) = SafetyContext(plan, profile, verified, pkg, checksum = checksum, approvals = approvals)

    class Rig(val device: FakeFastbootDevice, val engine: OperationEngine, val client: FastbootClient, val reader: FastbootIdentityReader)

    fun rig(device: FakeFastbootDevice = FakeFastbootDevice(), policy: SafetyPolicy = SafetyPolicy.standard(SafetyConfig(requireTrustedChecksum = false)), log: com.example.otgfastbootflasher.core.logging.OperationLog? = null, fastbootdPieceLimitBytes: Long = 64L * 1024 * 1024): Rig {
        val client = FastbootClient(device, FastbootClient.Config(commandTimeoutMs = 50, longCommandTimeoutMs = 50, writeTimeoutMs = 50))
        val reader = FastbootIdentityReader(client) { 0L }
        val engine = OperationEngine(client, reader, device, policy, log, EngineConfig(rebootDisconnectWaitMs = 50, pollMs = 1, sleep = {}, clock = { 0L }, fastbootdPieceLimitBytes = fastbootdPieceLimitBytes))
        return Rig(device, engine, client, reader)
    }

    /** Reads and verifies the device against the profile, as the app does when the user presses "Verify". */
    fun verify(rig: Rig, profile: DeviceProfile): VerifiedIdentity {
        val snap = rig.reader.read(rig.device.sessionId)
        return (IdentityVerifier.verify(snap, profile) as IdentityVerdict.Verified).identity
    }

    fun sha(bytes: ByteArray) = Sha256.hex(bytes)
}

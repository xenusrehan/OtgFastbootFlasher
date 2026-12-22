package com.example.otgfastbootflasher.core.fastboot

import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceSnapshot
import com.example.otgfastbootflasher.core.firmware.VbmetaPatcher
import com.example.otgfastbootflasher.core.safety.IdentityVerdict
import com.example.otgfastbootflasher.core.safety.IdentityVerifier

/** A validated Fastboot CLI command translated to its exact wire string. */
data class ParsedFastbootCommand(
    val wireCommand: String,
    val displayCommand: String,
    val isDestructive: Boolean,
    val warning: String? = null,
    val expectsDisconnect: Boolean = false,
    val isBootloaderLock: Boolean = false,
    val flashPartition: String? = null,
    val disableVerity: Boolean = false,
    val disableVerification: Boolean = false,
)

sealed class FastbootCommandParseResult {
    data class Valid(val command: ParsedFastbootCommand) : FastbootCommandParseResult()
    data class Invalid(val reason: String) : FastbootCommandParseResult()
}

/** Hybrid safety decision for terminal `fastboot flash <partition>`. */
sealed class TerminalFlashGate {
    /** Device identity matches the loaded profile and the partition is in its flash allowlist. */
    data object AllowedByProfile : TerminalFlashGate()
    /** Partition is not hard-blocked, but requires an explicit user override checkbox. */
    data class RequiresOverride(val reason: String) : TerminalFlashGate()
    /** Partition is hard-blocked (boot-chain, raw LUN, calibration/IMEI) or device identity mismatches profile. */
    data class Refused(val reason: String) : TerminalFlashGate()
}

/**
 * Translates standard `fastboot ...` CLI syntax into Fastboot protocol wire commands.
 * Pure Kotlin with no Android dependencies so it can be unit-tested in `:core:test`.
 */
object FastbootCommandParser {

    /** Critical boot-chain, raw LUN, security, and calibration/IMEI partitions always refused by terminal `fastboot flash`. */
    private val TERMINAL_FLASH_BLOCKED_BASES = setOf(
        // Raw UFS LUN block devices & GPT padding
        "sda", "sdb", "sdc", "sdd", "sde", "sdf",
        "align_to_128k_1", "align_to_128k_2", "driver", "last_parti",
        // Boot chain & Qualcomm/MediaTek low-level firmware
        "abl", "xbl", "xbl_config", "xbl_ramdump", "tz", "hyp", "keymaster",
        "devcfg", "aop", "aop_config", "uefi", "uefisecapp", "uefivarstore", "shrm",
        "cpucp", "cpucp_dtb", "qupfw", "featenabler", "imagefv", "multiimgoem",
        "oplus_sec", "secdata", "storsec", "apdp", "apdp_full", "apdpb",
        "ddr", "dpm", "tzsc", "toolsfv", "preloader", "lk", "sbl1", "rpm", "sdi",
        "engineering_cdt", "qweslicstore", "vm-bootsys", "vm-persist",
        "preisp_dt", "preisp_dt_bk", "preisp_otp", "spunvm", "qmcs", "connsec", "dinfo",
        "logdump", "rawdump", "mdcompress", "mdm1oemnvbktmp",
        // Calibration, IMEI, NV, and device identity
        "persist", "modemst1", "modemst2", "fsg", "fsc", "cdt", "ocdt",
        "devinfo", "param", "frp", "keystore", "ssd", "misc",
        "oplusdycnvbk", "oplusstanvbk",
        "oplusreserve1", "oplusreserve2", "oplusreserve3", "oplusreserve4", "oplusreserve5",
        "nvram", "nvdata", "nvcfg", "protect1", "protect2", "efs",
    )

    fun isHardBlockedFlashPartition(partition: String): Boolean {
        val base = partition.lowercase().removeSuffix("_a").removeSuffix("_b")
        return base in TERMINAL_FLASH_BLOCKED_BASES
    }

    /**
     * Evaluates hybrid safety gating for terminal `fastboot flash <partition>`:
     * - Always refuses hard-blocked partitions (raw LUNs, boot-chain, calibration/IMEI).
     * - When a [profile] is loaded: verifies [snapshot] identity against [profile]; partitions in
     *   `profile.flashAllowlist` return [TerminalFlashGate.AllowedByProfile], others return [TerminalFlashGate.RequiresOverride].
     * - When no [profile] is loaded: returns [TerminalFlashGate.RequiresOverride] with an unknown-device warning.
     */
    fun evaluateTerminalFlash(
        partition: String,
        profile: DeviceProfile?,
        snapshot: DeviceSnapshot?,
    ): TerminalFlashGate {
        if (!FastbootClient.isValidPartitionName(partition)) {
            return TerminalFlashGate.Refused("Invalid partition name '$partition'.")
        }
        if (isHardBlockedFlashPartition(partition)) {
            return TerminalFlashGate.Refused(
                "Refused: '$partition' is a critical boot-chain, raw LUN, or calibration partition and cannot be flashed from the terminal.",
            )
        }
        if (profile != null) {
            if (snapshot == null) {
                return TerminalFlashGate.Refused(
                    "Device identity has not been read yet. Refresh device info before flashing with profile '${profile.id}'.",
                )
            }
            when (val verdict = IdentityVerifier.verify(snapshot, profile)) {
                is IdentityVerdict.NotVerified -> {
                    return TerminalFlashGate.Refused(
                        "Connected device does not match profile '${profile.id}': ${verdict.violations.joinToString("; ") { it.message }}",
                    )
                }
                is IdentityVerdict.Verified -> {
                    val inAllowlist = partition in profile.flashAllowlist ||
                        ("${partition}_a" in profile.flashAllowlist && "${partition}_b" in profile.flashAllowlist)
                    return if (inAllowlist) {
                        TerminalFlashGate.AllowedByProfile
                    } else {
                        TerminalFlashGate.RequiresOverride(
                            "Partition '$partition' is outside profile '${profile.id}' flash allowlist. Confirm override only if you are sure this image belongs on '$partition'.",
                        )
                    }
                }
            }
        }
        return TerminalFlashGate.RequiresOverride(
            "No device profile is loaded — device identity and partition allowlist are unverified. Confirm you are flashing the right image for this exact phone.",
        )
    }

    fun parse(rawInput: String): FastbootCommandParseResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return FastbootCommandParseResult.Invalid("Enter a Fastboot command.")
        val tokens = trimmed.split(Regex("\\s+")).toMutableList()
        if (tokens.first().equals("fastboot", ignoreCase = true)) {
            tokens.removeAt(0)
        }
        if (tokens.isEmpty()) return FastbootCommandParseResult.Invalid("Enter a command after 'fastboot'.")

        var disableVerity = false
        var disableVerification = false
        while (tokens.isNotEmpty()) {
            when (tokens.first().lowercase()) {
                "--disable-verity" -> {
                    disableVerity = true
                    tokens.removeAt(0)
                }
                "--disable-verification" -> {
                    disableVerification = true
                    tokens.removeAt(0)
                }
                else -> break
            }
        }
        if (tokens.isEmpty()) {
            return FastbootCommandParseResult.Invalid("Enter a command after AVB flags (e.g. fastboot --disable-verity --disable-verification flash vbmeta).")
        }

        val cmd = tokens[0].lowercase()
        val rawArgs = tokens.drop(1)
        val args = if (cmd == "flash") {
            val filtered = ArrayList<String>(rawArgs.size)
            for (tok in rawArgs) {
                when (tok.lowercase()) {
                    "--disable-verity" -> disableVerity = true
                    "--disable-verification" -> disableVerification = true
                    else -> filtered += tok
                }
            }
            filtered
        } else {
            if (disableVerity || disableVerification) {
                return FastbootCommandParseResult.Invalid("--disable-verity / --disable-verification can only be used with 'flash <vbmeta*>'.")
            }
            rawArgs
        }

        val parsed = when {
            cmd == "flash" -> {
                if (args.isEmpty() || args.size > 2) {
                    return FastbootCommandParseResult.Invalid(
                        "Usage: fastboot [--disable-verity] [--disable-verification] flash <partition> [filename] (pick the .img file or press Run to choose one)",
                    )
                }
                val part = args[0]
                if (!FastbootClient.isValidPartitionName(part)) {
                    return FastbootCommandParseResult.Invalid("Invalid partition name '$part'.")
                }
                if (isHardBlockedFlashPartition(part)) {
                    return FastbootCommandParseResult.Invalid(
                        "Refused: '$part' is a critical boot-chain, raw LUN, or calibration partition and cannot be flashed from the terminal (hard-brick / IMEI loss risk).",
                    )
                }
                if ((disableVerity || disableVerification) && !VbmetaPatcher.isVbmetaPartition(part)) {
                    return FastbootCommandParseResult.Invalid(
                        "--disable-verity / --disable-verification only apply to vbmeta* partitions, not '$part'.",
                    )
                }
                val flagPrefix = VbmetaPatcher.formatFlags(disableVerity, disableVerification).let { if (it.isEmpty()) "" else "$it " }
                val display = if (args.size == 2) "fastboot ${flagPrefix}flash $part ${args[1]}" else "fastboot ${flagPrefix}flash $part"
                val avbNote = if (disableVerity || disableVerification) {
                    " Will patch the AVB0 header in memory (${VbmetaPatcher.formatFlags(disableVerity, disableVerification)}) before flashing."
                } else {
                    ""
                }
                ParsedFastbootCommand(
                    wireCommand = "flash:$part",
                    displayCommand = display,
                    isDestructive = true,
                    warning = "Flashes the selected image directly to partition '$part' outside SafetyPolicy.$avbNote Make sure you are in the right mode (Fastboot vs. FastbootD for logical partitions) and that the image matches this device.",
                    flashPartition = part,
                    disableVerity = disableVerity,
                    disableVerification = disableVerification,
                )
            }

            cmd == "update" || cmd == "boot" || cmd == "flashall" ->
                return FastbootCommandParseResult.Invalid(
                    "Only single-image 'flash <partition>' is supported in the terminal. For full ROM packages use the Operation plan tab.",
                )

            cmd == "getvar" -> {
                if (args.size != 1) return FastbootCommandParseResult.Invalid("Usage: getvar <variable|all>")
                val name = args[0]
                ParsedFastbootCommand("getvar:$name", "fastboot getvar $name", isDestructive = false)
            }

            cmd == "reboot" -> {
                when (args.size) {
                    0 -> ParsedFastbootCommand("reboot", "fastboot reboot", isDestructive = false, expectsDisconnect = true)
                    1 -> when (args[0].lowercase()) {
                        "bootloader" -> ParsedFastbootCommand("reboot-bootloader", "fastboot reboot bootloader", isDestructive = false, expectsDisconnect = true)
                        "fastboot" -> ParsedFastbootCommand("reboot-fastboot", "fastboot reboot fastboot", isDestructive = false, expectsDisconnect = true)
                        "recovery" -> ParsedFastbootCommand("reboot-recovery", "fastboot reboot recovery", isDestructive = false, expectsDisconnect = true)
                        else -> return FastbootCommandParseResult.Invalid("Unknown reboot target '${args[0]}'. Use bootloader, fastboot, or recovery.")
                    }
                    else -> return FastbootCommandParseResult.Invalid("Usage: reboot [bootloader|fastboot|recovery]")
                }
            }

            cmd == "reboot-bootloader" && args.isEmpty() ->
                ParsedFastbootCommand("reboot-bootloader", "fastboot reboot-bootloader", isDestructive = false, expectsDisconnect = true)

            cmd == "reboot-fastboot" && args.isEmpty() ->
                ParsedFastbootCommand("reboot-fastboot", "fastboot reboot-fastboot", isDestructive = false, expectsDisconnect = true)

            cmd == "reboot-recovery" && args.isEmpty() ->
                ParsedFastbootCommand("reboot-recovery", "fastboot reboot-recovery", isDestructive = false, expectsDisconnect = true)

            cmd == "continue" && args.isEmpty() ->
                ParsedFastbootCommand("continue", "fastboot continue", isDestructive = false, expectsDisconnect = true)

            cmd == "flashing" -> {
                if (args.size != 1) return FastbootCommandParseResult.Invalid("Usage: flashing <lock|unlock|lock_critical|unlock_critical|get_unlock_ability>")
                val sub = args[0].lowercase()
                when (sub) {
                    "get_unlock_ability" ->
                        ParsedFastbootCommand("flashing get_unlock_ability", "fastboot flashing get_unlock_ability", isDestructive = false)
                    "lock", "lock_critical" ->
                        ParsedFastbootCommand(
                            "flashing $sub",
                            "fastboot flashing $sub",
                            isDestructive = true,
                            warning = "REGION CHECK REQUIRED: Locking the bootloader wipes all user data and enforces strict Verified Boot. Verify your phone's exact regional variant matches the installed official stock ROM before locking. Locking on a cross-region or custom ROM can permanently brick the phone.",
                            isBootloaderLock = true,
                        )
                    "unlock", "unlock_critical" ->
                        ParsedFastbootCommand(
                            "flashing $sub",
                            "fastboot flashing $sub",
                            isDestructive = true,
                            warning = "Unlocking the bootloader wipes all user data and requires confirmation on the phone's screen.",
                        )
                    else -> return FastbootCommandParseResult.Invalid("Unknown flashing subcommand '$sub'.")
                }
            }

            cmd == "set_active" || cmd.startsWith("--set-active=") -> {
                val slot = if (cmd == "set_active") {
                    if (args.size != 1) return FastbootCommandParseResult.Invalid("Usage: set_active <a|b>")
                    args[0].lowercase()
                } else {
                    cmd.removePrefix("--set-active=").lowercase()
                }
                if (slot != "a" && slot != "b") return FastbootCommandParseResult.Invalid("Active slot must be 'a' or 'b'.")
                ParsedFastbootCommand(
                    "set_active:$slot",
                    "fastboot set_active $slot",
                    isDestructive = true,
                    warning = "Switches the phone's active boot slot to '$slot'. Make sure slot '$slot' has a bootable OS.",
                )
            }

            cmd == "erase" -> {
                if (args.size != 1) return FastbootCommandParseResult.Invalid("Usage: erase <partition>")
                val part = args[0]
                if (!FastbootClient.isValidPartitionName(part)) return FastbootCommandParseResult.Invalid("Invalid partition name '$part'.")
                ParsedFastbootCommand(
                    "erase:$part",
                    "fastboot erase $part",
                    isDestructive = true,
                    warning = "Permanently erases partition '$part'. Erasing critical partitions (like persist, modemst, abl, or xbl) can brick the phone.",
                )
            }

            cmd == "create-logical-partition" -> {
                if (args.size != 2) return FastbootCommandParseResult.Invalid("Usage: create-logical-partition <partition> <size-bytes>")
                val part = args[0]
                val size = args[1].toLongOrNull() ?: return FastbootCommandParseResult.Invalid("Size '${args[1]}' must be a non-negative integer in bytes.")
                if (!FastbootClient.isValidPartitionName(part) || size < 0) return FastbootCommandParseResult.Invalid("Invalid partition name or negative size.")
                ParsedFastbootCommand(
                    "create-logical-partition:$part:$size",
                    "fastboot create-logical-partition $part $size",
                    isDestructive = true,
                    warning = "Creates logical partition '$part' ($size bytes) inside 'super' (requires FastbootD mode).",
                )
            }

            cmd == "resize-logical-partition" -> {
                if (args.size != 2) return FastbootCommandParseResult.Invalid("Usage: resize-logical-partition <partition> <size-bytes>")
                val part = args[0]
                val size = args[1].toLongOrNull() ?: return FastbootCommandParseResult.Invalid("Size '${args[1]}' must be a non-negative integer in bytes.")
                if (!FastbootClient.isValidPartitionName(part) || size < 0) return FastbootCommandParseResult.Invalid("Invalid partition name or negative size.")
                ParsedFastbootCommand(
                    "resize-logical-partition:$part:$size",
                    "fastboot resize-logical-partition $part $size",
                    isDestructive = true,
                    warning = "Resizes logical partition '$part' to $size bytes inside 'super' (requires FastbootD mode).",
                )
            }

            cmd == "delete-logical-partition" -> {
                if (args.size != 1) return FastbootCommandParseResult.Invalid("Usage: delete-logical-partition <partition>")
                val part = args[0]
                if (!FastbootClient.isValidPartitionName(part)) return FastbootCommandParseResult.Invalid("Invalid partition name '$part'.")
                ParsedFastbootCommand(
                    "delete-logical-partition:$part",
                    "fastboot delete-logical-partition $part",
                    isDestructive = true,
                    warning = "Deletes logical partition '$part' from 'super' (requires FastbootD mode).",
                )
            }

            cmd == "snapshot-update" -> {
                if (args.size != 1 || args[0].lowercase() !in setOf("cancel", "merge")) {
                    return FastbootCommandParseResult.Invalid("Usage: snapshot-update <cancel|merge>")
                }
                val action = args[0].lowercase()
                ParsedFastbootCommand(
                    "snapshot-update:$action",
                    "fastboot snapshot-update $action",
                    isDestructive = true,
                    warning = "Runs Virtual A/B snapshot-update:$action on the device.",
                )
            }

            cmd == "oem" -> {
                if (args.isEmpty()) return FastbootCommandParseResult.Invalid("Usage: oem <subcommand...>")
                val wire = "oem ${args.joinToString(" ")}"
                ParsedFastbootCommand(
                    wire,
                    "fastboot $wire",
                    isDestructive = true,
                    warning = "Vendor OEM command sent directly to the bootloader outside SafetyPolicy.",
                )
            }

            cmd == "raw" -> {
                if (args.isEmpty()) return FastbootCommandParseResult.Invalid("Usage: raw <exact-wire-command>")
                val wire = args.joinToString(" ")
                ParsedFastbootCommand(
                    wire,
                    "raw: $wire",
                    isDestructive = true,
                    warning = "Raw Fastboot wire command sent verbatim to the device outside SafetyPolicy.",
                )
            }

            else -> {
                val wire = tokens.joinToString(" ")
                ParsedFastbootCommand(
                    wire,
                    wire,
                    isDestructive = true,
                    warning = "Custom Fastboot command sent verbatim to the device outside SafetyPolicy.",
                )
            }
        }

        if (parsed.wireCommand.length > FastbootClient.MAX_COMMAND_BYTES) {
            return FastbootCommandParseResult.Invalid("Fastboot commands cannot exceed ${FastbootClient.MAX_COMMAND_BYTES} bytes.")
        }
        if (!parsed.wireCommand.all { it.code in 0x20..0x7E }) {
            return FastbootCommandParseResult.Invalid("Fastboot commands must contain only printable ASCII characters.")
        }
        return FastbootCommandParseResult.Valid(parsed)
    }
}

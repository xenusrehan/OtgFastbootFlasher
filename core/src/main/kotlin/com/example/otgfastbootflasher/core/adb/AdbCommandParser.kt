package com.example.otgfastbootflasher.core.adb

/** A validated ADB CLI command translated to its exact ADB protocol service string. */
data class ParsedAdbCommand(
    val service: String,
    val displayCommand: String,
    val isDestructive: Boolean,
    val warning: String? = null,
    val expectsDisconnect: Boolean = false,
)

sealed class AdbCommandParseResult {
    data class Valid(val command: ParsedAdbCommand) : AdbCommandParseResult()
    data class Invalid(val reason: String) : AdbCommandParseResult()
}

/**
 * Translates standard `adb ...` CLI syntax (like `adb shell ...`, `adb logcat ...`, `adb reboot ...`)
 * into ADB protocol service strings for the opt-in Command Terminal.
 */
object AdbCommandParser {

    private val DESTRUCTIVE_SHELL_PATTERNS = listOf(
        Regex("\\bpm\\s+(uninstall|disable|disable-user|clear|hide|revoke)\\b"),
        Regex("\\bcmd\\s+package\\s+(uninstall|disable)\\b"),
        Regex("\\b(rm|rmdir|dd|mkfs|wipe|format)\\b"),
        Regex("\\bsettings\\s+(put|delete)\\b"),
        Regex("\\b(reboot|svc\\s+power\\s+shutdown)\\b"),
        Regex("\\bsetprop\\b"),
    )

    fun parse(rawInput: String): AdbCommandParseResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return AdbCommandParseResult.Invalid("Enter an ADB command.")
        if (trimmed.contains('\u0000') || trimmed.contains('\n') || trimmed.contains('\r')) {
            return AdbCommandParseResult.Invalid("Single-line commands only.")
        }

        val withoutPrefix = if (trimmed.equals("adb", ignoreCase = true)) {
            ""
        } else if (trimmed.length > 4 && trimmed.substring(0, 4).equals("adb ", ignoreCase = true)) {
            trimmed.substring(4).trim()
        } else {
            trimmed
        }
        if (withoutPrefix.isEmpty()) return AdbCommandParseResult.Invalid("Enter a command after 'adb'.")

        val parts = withoutPrefix.split(Regex("\\s+"))
        val cmd = parts[0].lowercase()
        val rest = withoutPrefix.substring(parts[0].length).trim()

        return when (cmd) {
            "push", "pull", "install", "install-multiple", "sideload", "backup", "restore" ->
                AdbCommandParseResult.Invalid(
                    "File-transfer commands like 'adb $cmd' are not supported in the text terminal (use the Recovery / Sideload tab for sideloading).",
                )

            "reboot" -> {
                val target = rest.lowercase()
                val service = when (target) {
                    "" -> "reboot:"
                    "bootloader" -> "reboot:bootloader"
                    "fastboot" -> "reboot:fastboot"
                    "recovery" -> "reboot:recovery"
                    "sideload" -> "reboot:sideload"
                    else -> return AdbCommandParseResult.Invalid("Unknown reboot target '$target'. Use bootloader, fastboot, recovery, or sideload.")
                }
                val disp = if (target.isEmpty()) "adb reboot" else "adb reboot $target"
                AdbCommandParseResult.Valid(ParsedAdbCommand(service, disp, isDestructive = false, expectsDisconnect = true))
            }

            "reboot-bootloader" ->
                AdbCommandParseResult.Valid(ParsedAdbCommand("reboot:bootloader", "adb reboot bootloader", isDestructive = false, expectsDisconnect = true))

            "logcat" -> {
                // Ensure logcat dumps and exits instead of streaming forever if neither -d nor -c was given.
                val tokens = rest.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val hasDumpOrClear = tokens.any { it == "-d" || it == "-c" || it == "--clear" }
                val effectiveArgs = if (hasDumpOrClear) rest else if (rest.isEmpty()) "-d -t 100" else "-d $rest"
                val service = "shell:logcat $effectiveArgs"
                AdbCommandParseResult.Valid(ParsedAdbCommand(service, "adb logcat $effectiveArgs", isDestructive = false))
            }

            "shell" -> {
                if (rest.isEmpty()) return AdbCommandParseResult.Invalid("Usage: adb shell <command>")
                buildShellCommand(stripBalancedOuterQuotes(rest))
            }

            else -> {
                // Allow typing bare Android shell commands directly (e.g. `getprop ro.build.display.id`, `pm list packages`).
                buildShellCommand(withoutPrefix)
            }
        }
    }

    /**
     * Strips a single pair of matching outer quotes (`"..."` or `'...'`) only when the entire string is one
     * balanced quoted token (so `adb shell "mount | grep x"` works as expected while `"a" "b"` is left untouched).
     */
    internal fun stripBalancedOuterQuotes(raw: String): String {
        if (raw.length < 2) return raw
        val q = raw.first()
        if ((q != '"' && q != '\'') || raw.last() != q) return raw
        var i = 1
        while (i < raw.length - 1) {
            val c = raw[i]
            if (q == '"' && c == '\\' && i + 1 < raw.length - 1) {
                i += 2
                continue
            }
            if (c == q) return raw // outer quote closed before the end (e.g. "a" "b")
            i++
        }
        val inner = raw.substring(1, raw.length - 1).trim()
        return if (inner.isEmpty()) raw else inner
    }

    private fun buildShellCommand(shellCmd: String): AdbCommandParseResult {
        val lower = shellCmd.lowercase()
        val destructive = DESTRUCTIVE_SHELL_PATTERNS.any { it.containsMatchIn(lower) }
        val warning = if (destructive) {
            "This ADB shell command modifies device state or packages directly outside SafetyPolicy."
        } else {
            null
        }
        return AdbCommandParseResult.Valid(
            ParsedAdbCommand(
                service = "shell:$shellCmd",
                displayCommand = "adb shell $shellCmd",
                isDestructive = destructive,
                warning = warning,
                expectsDisconnect = Regex("\\breboot\\b").containsMatchIn(lower),
            ),
        )
    }
}

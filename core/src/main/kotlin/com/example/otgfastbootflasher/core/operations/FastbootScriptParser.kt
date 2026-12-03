package com.example.otgfastbootflasher.core.operations

/** One Fastboot action extracted statically from a `.bat` or `.sh` script (never executed). */
sealed class ScriptAction {
    data class SetActiveSlot(val slot: String) : ScriptAction()
    data class Flash(val partition: String, val imageToken: String, val slotAll: Boolean = false) : ScriptAction()
    data class Erase(val partition: String) : ScriptAction()
    data object WipeUserdata : ScriptAction()
    data class Reboot(val target: RebootTarget) : ScriptAction()
}

data class ParsedFlashScript(
    val scriptName: String,
    val actions: List<ScriptAction>,
    val skippedNotes: List<String>,
)

/**
 * Read-only static parser for Windows `.bat` and Linux `.sh` Fastboot flash scripts (such as Port ROM flashers).
 * Scripts are NEVER executed: only recognized `fastboot` invocations are extracted and handed to [PortRomPlanner],
 * where every step still passes through [com.example.otgfastbootflasher.core.safety.SafetyPolicy].
 */
object FastbootScriptParser {

    fun parse(scriptName: String, text: String): ParsedFlashScript {
        val actions = ArrayList<ScriptAction>()
        val skipped = ArrayList<String>()

        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#") || line.startsWith("::") || line.startsWith(":") ||
                line.startsWith("rem ", ignoreCase = true) || line.startsWith("@echo", ignoreCase = true) ||
                line.startsWith("echo", ignoreCase = true)
            ) continue

            val tokens = tokenize(line)
            if (tokens.isEmpty()) continue
            val fbIdx = findFastbootInvocationIndex(tokens) ?: continue
            val args = tokens.drop(fbIdx + 1)
                .filterNot { it == "2>&1" || it.startsWith(">") || it == "\\" }
            if (args.isEmpty()) continue

            parseFastbootArgs(args, actions, skipped)
        }
        return ParsedFlashScript(scriptName, actions, skipped)
    }

    private fun parseFastbootArgs(
        rawArgs: List<String>,
        actions: MutableList<ScriptAction>,
        skipped: MutableList<String>,
    ) {
        // Parse leading global flags that can appear before the subcommand (e.g. `fastboot -s SERIAL --slot=a flash ...`)
        var idx = 0
        var globalSlotAll = false
        var globalSlotSuffix: String? = null
        while (idx < rawArgs.size) {
            val tok = rawArgs[idx].lowercase()
            when {
                tok == "--slot=all" -> { globalSlotAll = true; idx++ }
                tok == "--slot=a" -> { globalSlotSuffix = "a"; idx++ }
                tok == "--slot=b" -> { globalSlotSuffix = "b"; idx++ }
                tok == "-s" && idx + 1 < rawArgs.size -> idx += 2
                tok == "-s" -> idx++
                else -> break
            }
        }
        if (idx >= rawArgs.size) {
            skipped += "Ignored incomplete fastboot line: 'fastboot ${rawArgs.joinToString(" ")}'"
            return
        }
        val args = rawArgs.drop(idx)
        val first = args[0].lowercase()
        when {
            first == "--version" || first == "devices" || first == "getvar" -> Unit

            first == "-w" -> actions += ScriptAction.WipeUserdata

            first.startsWith("--set-active=") -> {
                val slot = first.removePrefix("--set-active=").trim()
                if (slot == "a" || slot == "b") actions += ScriptAction.SetActiveSlot(slot)
                else skipped += "Ignored unsupported slot in 'fastboot ${rawArgs.joinToString(" ")}'"
            }

            first == "set_active" && args.size >= 2 -> {
                val slot = args[1].lowercase()
                if (slot == "a" || slot == "b") actions += ScriptAction.SetActiveSlot(slot)
                else skipped += "Ignored unsupported slot in 'fastboot ${rawArgs.joinToString(" ")}'"
            }

            first == "flash" -> {
                var i = 1
                var slotAll = globalSlotAll
                var slotSuffix: String? = globalSlotSuffix
                while (i < args.size && args[i].startsWith("-")) {
                    val flag = args[i].lowercase()
                    when {
                        flag == "--slot=all" -> slotAll = true
                        flag == "--slot=a" -> slotSuffix = "a"
                        flag == "--slot=b" -> slotSuffix = "b"
                        flag == "--disable-verity" || flag == "--disable-verification" ->
                            skipped += "Note: flag '$flag' is ignored (pre-patched vbmeta.img should be used)"
                        else -> skipped += "Ignored unrecognized flash flag '$flag'"
                    }
                    i++
                }
                if (i + 1 < args.size) {
                    val rawPart = args[i]
                    val part = if (slotSuffix != null && !rawPart.endsWith("_a") && !rawPart.endsWith("_b")) {
                        "${rawPart}_$slotSuffix"
                    } else {
                        rawPart
                    }
                    val imgTok = cleanImageToken(args[i + 1])
                    actions += ScriptAction.Flash(part, imgTok, slotAll = slotAll)
                } else {
                    skipped += "Ignored incomplete flash command: 'fastboot ${rawArgs.joinToString(" ")}'"
                }
            }

            first == "erase" && args.size >= 2 -> {
                actions += ScriptAction.Erase(args[1])
            }

            first == "reboot" -> {
                val target = when (args.getOrNull(1)?.lowercase()) {
                    null -> RebootTarget.NORMAL
                    "bootloader" -> RebootTarget.BOOTLOADER
                    "fastboot" -> RebootTarget.FASTBOOTD
                    "recovery" -> RebootTarget.RECOVERY
                    else -> null
                }
                if (target != null) actions += ScriptAction.Reboot(target)
                else skipped += "Ignored unsupported reboot target: 'fastboot ${rawArgs.joinToString(" ")}'"
            }

            first == "reboot-bootloader" -> actions += ScriptAction.Reboot(RebootTarget.BOOTLOADER)
            first == "reboot-fastboot" -> actions += ScriptAction.Reboot(RebootTarget.FASTBOOTD)
            first == "reboot-recovery" -> actions += ScriptAction.Reboot(RebootTarget.RECOVERY)

            first == "delete-logical-partition" || first == "create-logical-partition" || first == "resize-logical-partition" ->
                skipped += "Logical-partition script command '${args.joinToString(" ")}' is handled by Stock Restore Phase 2 instead"

            else ->
                skipped += "Ignored unrecognized script command: 'fastboot ${rawArgs.joinToString(" ")}'"
        }
    }

    private fun findFastbootInvocationIndex(tokens: List<String>): Int? {
        for (i in tokens.indices) {
            val t = tokens[i].lowercase()
            if (t == "fastboot" || t == "fastboot.exe" || t.endsWith("/fastboot") ||
                t.endsWith("\\fastboot.exe") || t == "%fb%" || t == "\$fb" || t == "\${fb}" ||
                t == "\$fastboot" || t == "\${fastboot}"
            ) {
                return i
            }
        }
        return null
    }

    private fun cleanImageToken(raw: String): String {
        var s = raw
            .replace("%ROOT%", "", ignoreCase = true)
            .replace("%~dp0", "", ignoreCase = true)
            .replace("\${ROOT}/", "", ignoreCase = true)
            .replace("\$ROOT/", "", ignoreCase = true)
            .replace('\\', '/')
        if (s.contains('/')) s = s.substringAfterLast('/')
        return s.trim()
    }

    private fun tokenize(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (c in line) {
            when {
                quote != null && c == quote -> quote = null
                quote == null && (c == '"' || c == '\'') -> quote = c
                quote == null && c.isWhitespace() -> {
                    if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) }
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }
}

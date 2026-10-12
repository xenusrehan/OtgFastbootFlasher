package com.example.otgfastbootflasher.core.logging

/**
 * Removes device identifiers from text before it is logged or shown in history.
 * Serial numbers are reduced to their last four characters; IMEI-like 15-digit runs and MAC-like addresses are masked.
 */
class Redactor(serials: Collection<String> = emptyList()) {
    private val knownSerials = serials.filter { it.length >= 4 }.toSet()

    fun redact(text: String): String {
        var out = text
        for (s in knownSerials) out = out.replace(s, mask(s))
        out = SERIAL_LINE.replace(out) { m -> "${m.groupValues[1]}${mask(m.groupValues[2])}" }
        out = IMEI.replace(out) { m -> "IMEI(…${m.value.takeLast(4)})" }
        out = MAC.replace(out, "xx:xx:xx:xx:xx:xx")
        return out
    }

    companion object {
        private val SERIAL_LINE = Regex("(?i)(serial(?:no|\\s*number)?\\s*[:=]\\s*)(\\S+)")
        private val IMEI = Regex("(?<!\\d)\\d{15}(?!\\d)")
        private val MAC = Regex("(?i)\\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\\b")

        fun mask(serial: String): String = if (serial.length <= 4) "…" + serial else "…" + serial.takeLast(4)
    }
}

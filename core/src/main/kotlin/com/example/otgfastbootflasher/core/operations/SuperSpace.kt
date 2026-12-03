package com.example.otgfastbootflasher.core.operations

/**
 * Whether the logical partitions of a restore fit into the phone's `super` partition, worked out from what the phone
 * itself reports in FastbootD (`partition-size:<name>`, `is-logical:<name>`).
 *
 * This is a pre-flight check, not a guarantee: it cannot see the dynamic-partition GROUP size limit, which is only in the
 * OTA manifest and the on-device metadata. It exists because a restore deletes the current partitions first; if the new
 * ones then do not fit, the phone is left without a system partition.
 */
data class SuperSpaceReport(
    val superSize: Long,
    /** Space still occupied after this plan's deletes (partitions it does not delete, including leftover `-cow` snapshots). */
    val retainedBytes: Long,
    /** Sum of the new partitions, each rounded up to [SuperSpace.ALIGN_BYTES]. */
    val neededBytes: Long,
    /** Held back for the logical-partition metadata. */
    val reserveBytes: Long,
    /** Names still present in `super` after the plan (the ones that keep [retainedBytes] occupied). */
    val retainedNames: List<String>,
) {
    val freeBytes: Long get() = superSize - retainedBytes
    /** Positive = this many bytes too many; zero or negative = fits with that much to spare. */
    val shortByBytes: Long get() = neededBytes + reserveBytes - freeBytes
    val fits: Boolean get() = shortByBytes <= 0
}

object SuperSpace {
    const val ALIGN_BYTES: Long = 1L shl 20
    const val RESERVE_BYTES: Long = 16L shl 20

    /** `0x41BDB000` (hex) or plain decimal, as fastboot reports sizes. */
    fun parseSize(raw: String?): Long? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        return if (t.startsWith("0x", ignoreCase = true)) t.substring(2).toLongOrNull(16) else t.toLongOrNull()
    }

    fun superSize(vars: Map<String, String>): Long? = parseSize(vars["partition-size:super"])?.takeIf { it > 0 }

    /**
     * Logical partitions the phone says exist, with their sizes. Only partitions with `is-logical:<name>: yes` and a
     * readable `partition-size:<name>` count. Empty when the phone gave no userspace information (e.g. bootloader mode),
     * which callers treat as "cannot check".
     */
    fun existingLogical(vars: Map<String, String>): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        for ((k, v) in vars) {
            if (!k.startsWith("is-logical:") || !v.trim().equals("yes", ignoreCase = true)) continue
            val name = k.removePrefix("is-logical:")
            val size = parseSize(vars["partition-size:$name"]) ?: continue
            out[name] = size
        }
        return out
    }

    fun alignUp(bytes: Long): Long = (bytes + ALIGN_BYTES - 1) / ALIGN_BYTES * ALIGN_BYTES

    /** Null when the phone gave no `super` size or no logical-partition list, i.e. the check cannot be made. */
    fun evaluate(vars: Map<String, String>, removing: Set<String>, creating: Map<String, Long>): SuperSpaceReport? {
        val superSize = superSize(vars) ?: return null
        val existing = existingLogical(vars)
        if (existing.isEmpty()) return null
        val retained = existing.filterKeys { it !in removing }
        return SuperSpaceReport(
            superSize = superSize,
            retainedBytes = retained.values.sum(),
            neededBytes = creating.values.sumOf { alignUp(it) },
            reserveBytes = RESERVE_BYTES,
            retainedNames = retained.keys.toList(),
        )
    }

    fun gib(bytes: Long): String = "%.2f GiB".format(bytes.toDouble() / (1L shl 30))
}

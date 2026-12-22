package com.example.otgfastbootflasher.core.firmware

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

enum class EntryKind { IMAGE, ANDROID_INFO, OTG_MANIFEST, MTK_XML, EXECUTABLE_OR_SCRIPT, OTHER }

data class ZipEntryInfo(val name: String, val size: Long, val compressedSize: Long, val crc: Long, val kind: EntryKind)

enum class ZipProblemCode {
    CORRUPT_ARCHIVE, UNSAFE_PATH, DUPLICATE_ENTRY, TOO_MANY_ENTRIES, ENTRY_TOO_LARGE, ARCHIVE_TOO_LARGE, UNKNOWN_SIZE,
    CRC_MISMATCH, SIZE_MISMATCH, UNREADABLE_ENTRY,
}

data class ZipProblem(val code: ZipProblemCode, val entryName: String?, val message: String)

data class ZipInspection(val entries: List<ZipEntryInfo>, val problems: List<ZipProblem>) {
    val isUsable: Boolean get() = problems.isEmpty()
    fun problemsFor(name: String): List<ZipProblem> = problems.filter { it.entryName == name || it.entryName == null }
}

data class EntryVerification(val sha256: String?, val bytes: Long, val problem: ZipProblem?)

/**
 * Lists and verifies ZIP archives without extracting anything into memory or to disk.
 *
 * Entry names are only ever used as lookup keys, never as file-system paths. Anything that looks like a script or
 * executable is listed as [EntryKind.EXECUTABLE_OR_SCRIPT] and is never run.
 */
object ZipInspector {
    data class Limits(
        val maxEntries: Int = 20_000,
        val maxEntryBytes: Long = 64L shl 30,
        val maxTotalBytes: Long = 128L shl 30,
    )

    private val DRIVE = Regex("^[A-Za-z]:")
    private val EXEC_EXT = setOf("exe", "bat", "cmd", "sh", "ps1", "com", "msi", "dll", "so", "apk", "py", "vbs", "jar")

    fun isSafeEntryName(name: String): Boolean {
        if (name.isEmpty() || name.length > 255) return false
        if (name.startsWith("/") || name.startsWith("\\") || DRIVE.containsMatchIn(name)) return false
        if (name.contains('\\') || name.any { it.code < 0x20 || it.code == 0x7F }) return false
        return name.split('/').none { it == ".." || it == "." }
    }

    fun classify(name: String): EntryKind {
        val base = name.substringAfterLast('/').lowercase()
        val ext = base.substringAfterLast('.', "")
        return when {
            base == "android-info.txt" -> EntryKind.ANDROID_INFO
            base == "otg-manifest.txt" -> EntryKind.OTG_MANIFEST
            MtkScatterParser.isMtkXmlFileName(base) -> EntryKind.MTK_XML
            ext == "img" -> EntryKind.IMAGE
            ext in EXEC_EXT -> EntryKind.EXECUTABLE_OR_SCRIPT
            else -> EntryKind.OTHER
        }
    }

    /** Reads the central directory only. Truncated or malformed archives yield CORRUPT_ARCHIVE. */
    fun inspect(file: File, limits: Limits = Limits()): ZipInspection {
        val problems = ArrayList<ZipProblem>()
        val entries = ArrayList<ZipEntryInfo>()
        try {
            ZipFile(file).use { zf ->
                if (zf.size() > limits.maxEntries) {
                    problems += ZipProblem(ZipProblemCode.TOO_MANY_ENTRIES, null, "Archive has ${zf.size()} entries (limit ${limits.maxEntries})")
                    return ZipInspection(emptyList(), problems)
                }
                var total = 0L
                val it = zf.entries()
                while (it.hasMoreElements()) {
                    val e = it.nextElement()
                    if (e.isDirectory) continue
                    val name = e.name
                    if (!isSafeEntryName(name)) {
                        problems += ZipProblem(ZipProblemCode.UNSAFE_PATH, name.take(80), "Unsafe entry path (absolute, '..', backslash or control characters)")
                        continue
                    }
                    val size = e.size
                    if (size < 0) {
                        problems += ZipProblem(ZipProblemCode.UNKNOWN_SIZE, name, "Entry size is not recorded")
                        continue
                    }
                    if (size > limits.maxEntryBytes) {
                        problems += ZipProblem(ZipProblemCode.ENTRY_TOO_LARGE, name, "Entry is $size bytes (limit ${limits.maxEntryBytes})")
                    }
                    total += size
                    entries += ZipEntryInfo(name, size, e.compressedSize, e.crc, classify(name))
                }
                if (total > limits.maxTotalBytes) {
                    problems += ZipProblem(ZipProblemCode.ARCHIVE_TOO_LARGE, null, "Archive expands to $total bytes (limit ${limits.maxTotalBytes})")
                }
            }
        } catch (e: IOException) {
            problems += ZipProblem(ZipProblemCode.CORRUPT_ARCHIVE, null, "Archive cannot be read (corrupt or truncated): ${e.message}")
            return ZipInspection(emptyList(), problems)
        }
        problems += duplicates(entries)
        return ZipInspection(entries, problems)
    }

    private fun duplicates(entries: List<ZipEntryInfo>): List<ZipProblem> {
        val out = ArrayList<ZipProblem>()
        entries.groupBy { it.name.lowercase() }.values.filter { it.size > 1 }.forEach { group ->
            out += ZipProblem(
                ZipProblemCode.DUPLICATE_ENTRY, group.first().name,
                "Archive contains ${group.size} entries named '${group.first().name}' (or names differing only by case); refusing to guess which is meant",
            )
        }
        return out
    }

    /**
     * Streams one entry end to end, checking the CRC-32 and size recorded in the archive (java.util.zip.ZipFile does
     * NOT verify the CRC itself) and computing SHA-256. A mismatch means the data is corrupt or truncated.
     */
    fun verifyEntry(file: File, info: ZipEntryInfo, onProgress: ((Long) -> Unit)? = null): EntryVerification {
        try {
            ZipFile(file).use { zf ->
                val entry = zf.getEntry(info.name)
                    ?: return EntryVerification(null, 0, ZipProblem(ZipProblemCode.UNREADABLE_ENTRY, info.name, "Entry not found"))
                val md = MessageDigest.getInstance("SHA-256")
                val crc = CRC32()
                var total = 0L
                zf.getInputStream(entry).use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                        crc.update(buf, 0, n)
                        total += n
                        if (total > info.size) {
                            return EntryVerification(null, total, ZipProblem(ZipProblemCode.SIZE_MISMATCH, info.name, "Entry is larger than its recorded size"))
                        }
                        onProgress?.invoke(total)
                    }
                }
                if (total != info.size) {
                    return EntryVerification(null, total, ZipProblem(ZipProblemCode.SIZE_MISMATCH, info.name, "Entry is $total bytes but the archive records ${info.size} (truncated or corrupt)"))
                }
                if (crc.value != info.crc) {
                    return EntryVerification(null, total, ZipProblem(ZipProblemCode.CRC_MISMATCH, info.name, "CRC-32 does not match the archive (corrupt data)"))
                }
                return EntryVerification(Hex.encode(md.digest()), total, null)
            }
        } catch (e: IOException) {
            return EntryVerification(null, 0, ZipProblem(ZipProblemCode.UNREADABLE_ENTRY, info.name, "Entry cannot be read: ${e.message}"))
        }
    }

    /** Reads a small text entry (manifests). Returns null if missing, too large or unreadable. */
    fun readSmallText(file: File, info: ZipEntryInfo, maxBytes: Int = 64 * 1024): String? {
        if (info.size > maxBytes) return null
        return try {
            ZipFile(file).use { zf ->
                val e = zf.getEntry(info.name) ?: return null
                zf.getInputStream(e).use { String(BoundedIo.readAtMost(it, maxBytes), Charsets.UTF_8) }
            }
        } catch (_: IOException) {
            null
        }
    }
}

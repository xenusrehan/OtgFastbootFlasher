package com.example.otgfastbootflasher.core.firmware

import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import java.io.File
import java.io.IOException

/** Progress callback: (what is being done, bytes done, bytes total). */
typealias LoadProgress = (String, Long, Long) -> Unit

/**
 * Builds a [FirmwarePackage] from a file, ZIP archive, `payload.bin`, or set of image sources. Never executes anything
 * from the package and never trusts file names as paths. Problems are reported in the result, not thrown, so the UI can
 * show them; any blocking problem prevents flashing via the safety policy.
 */
object FirmwareLoader {
    /** Upper bound for a single partition image (32 GiB). Images larger than max-download-size are split via AndroidSparse. */
    private const val MAX_IMAGE_BYTES = 32L shl 30

    fun loadImageFile(file: File, progress: LoadProgress = { _, _, _ -> }): FirmwarePackage {
        val problems = ArrayList<PackageProblem>()
        val src = FileImageSource(file)
        val image = hashImage(src, null, null, problems, progress)
        val fileHash = image.sha256
        return FirmwarePackage(PackageKind.SINGLE_IMAGE, file.name, listOf(image), FirmwareCompatibility.NONE, problems, fileHash, emptyList())
    }

    fun loadDirectory(dir: File, progress: LoadProgress = { _, _, _ -> }): FirmwarePackage {
        val problems = ArrayList<PackageProblem>()
        if (!dir.isDirectory) {
            problems += PackageProblem("Not a directory", blocking = true)
            return FirmwarePackage(PackageKind.DIRECTORY, dir.name, emptyList(), FirmwareCompatibility.NONE, problems, null, emptyList())
        }
        // Direct children only; symbolic links are skipped so a directory cannot point outside itself.
        val children = (dir.listFiles() ?: emptyArray()).filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
        val images = children.filter { ZipInspector.classify(it.name) == EntryKind.IMAGE }.sortedBy { it.name }.map { FileImageSource(it) }
        val texts = HashMap<String, String>()
        children.filter { ZipInspector.classify(it.name) in setOf(EntryKind.ANDROID_INFO, EntryKind.OTG_MANIFEST) && it.length() <= 64 * 1024 }
            .forEach { texts[it.name.lowercase()] = it.readText() }
        val ignored = children.filter { ZipInspector.classify(it.name) == EntryKind.EXECUTABLE_OR_SCRIPT }.map { it.name }
        val scripts = children
            .filter { ZipInspector.classify(it.name) == EntryKind.EXECUTABLE_OR_SCRIPT && it.length() <= 64 * 1024 && isTextScriptName(it.name) }
            .associate { it.name to it.readText() }
        return loadSources(dir.name, PackageKind.DIRECTORY, images, texts, ignored, progress, scripts)
    }

    /**
     * Indexes a validated `payload.bin` for on-demand single-partition extraction (Approach 2).
     *
     * Partition images are NOT extracted upfront: each [FirmwareImage] uses a [PayloadPartitionImageSource] that stages
     * only the active partition into [stagingDirectory] when opened and evicts any prior partition image first.
     */
    fun loadPayload(
        label: String,
        payloadFile: File,
        stagingDirectory: File,
        packageSha256: String? = null,
        progress: LoadProgress = { _, _, _ -> },
    ): FirmwarePackage {
        val problems = ArrayList<PackageProblem>()
        val inspection = PayloadBinExtractor.inspect(payloadFile)
        val images = ArrayList<FirmwareImage>()
        for (spec in inspection.partitions.sortedBy { it.name }) {
            val source = PayloadPartitionImageSource(payloadFile, spec.name, spec.size, stagingDirectory, spec.manifestSha256)
            if (spec.size <= 0L) {
                problems += PackageProblem("${source.name} is empty", blocking = true, entryName = source.name)
                images += FirmwareImage(source.name, spec.size, null, Integrity.CORRUPT, source, suggest(source.name), spec.manifestSha256, null)
                continue
            }
            if (spec.size > MAX_IMAGE_BYTES) {
                problems += PackageProblem("${source.name} is larger than 32 GiB and exceeds the safety limit", blocking = true, entryName = source.name)
                images += FirmwareImage(source.name, spec.size, null, Integrity.CORRUPT, source, suggest(source.name), spec.manifestSha256, null)
                continue
            }
            if (spec.manifestSha256 != null && Hex.isSha256(spec.manifestSha256)) {
                val lower = spec.manifestSha256.lowercase()
                images += FirmwareImage(source.name, spec.size, lower, Integrity.INTACT, source, suggest(source.name), lower, null)
            } else {
                val img = hashImage(source, null, null, problems, progress)
                source.evictStaged()
                images += img
            }
        }
        val warnings = inspection.warnings.map { PackageProblem(it, blocking = false) }
        val ignored = listOf("payload.bin (${inspection.partitions.size} partition(s) indexed; extracted one at a time on demand)")
        return FirmwarePackage(
            kind = PackageKind.ZIP,
            label = label,
            images = images,
            compatibility = FirmwareCompatibility.NONE,
            problems = problems + warnings,
            packageSha256 = packageSha256,
            ignoredExecutables = ignored,
            logicalPartitions = inspection.logicalPartitions,
        )
    }

    /** Generic entry point used by the Android app for Storage Access Framework documents. */
    fun loadSources(
        label: String,
        kind: PackageKind,
        sources: List<ImageSource>,
        textFiles: Map<String, String>,
        ignoredExecutables: List<String> = emptyList(),
        progress: LoadProgress = { _, _, _ -> },
        scripts: Map<String, String> = emptyMap(),
    ): FirmwarePackage {
        val problems = ArrayList<PackageProblem>()
        val compat = parseCompatibility(textFiles, problems)
        val names = sources.map { it.name.lowercase() }
        names.groupBy { it }.filter { it.value.size > 1 }.keys.forEach {
            problems += PackageProblem("Several images are named '$it'; refusing to guess which is meant", blocking = true, entryName = it)
        }
        val images = sources.map { hashImage(it, compat.imageHashes[it.name], compat.imagePartitions[it.name], problems, progress) }
        if (images.isEmpty()) problems += PackageProblem("No .img files found", blocking = true)
        val packageHash = if (kind == PackageKind.SINGLE_IMAGE) images.singleOrNull()?.sha256 else null
        return FirmwarePackage(kind, label, images, compat, problems, packageHash, ignoredExecutables, scripts = scripts)
    }

    fun loadZip(file: File, progress: LoadProgress = { _, _, _ -> }): FirmwarePackage {
        val problems = ArrayList<PackageProblem>()
        val inspection = ZipInspector.inspect(file)
        inspection.problems.forEach { problems += PackageProblem(it.message, blocking = true, entryName = it.entryName) }
        if (inspection.entries.isEmpty() && inspection.problems.any { it.code == ZipProblemCode.CORRUPT_ARCHIVE || it.code == ZipProblemCode.TOO_MANY_ENTRIES }) {
            return FirmwarePackage(PackageKind.ZIP, file.name, emptyList(), FirmwareCompatibility.NONE, problems, null, emptyList())
        }
        val texts = HashMap<String, String>()
        inspection.entries.filter { it.kind == EntryKind.ANDROID_INFO || it.kind == EntryKind.OTG_MANIFEST }.forEach { e ->
            ZipInspector.readSmallText(file, e)?.let { texts[e.name.substringAfterLast('/').lowercase()] = it }
        }
        val compat = parseCompatibility(texts, problems)
        val images = ArrayList<FirmwareImage>()
        for (entry in inspection.entries.filter { it.kind == EntryKind.IMAGE }) {
            val blockedByInspection = inspection.problemsFor(entry.name).any { it.entryName == entry.name }
            val source = ZipEntryImageSource(file, entry.name, entry.size)
            val base = entry.name.substringAfterLast('/')
            if (blockedByInspection) {
                images += FirmwareImage(base, entry.size, null, Integrity.CORRUPT, source, suggest(base), compat.imageHashes[base], compat.imagePartitions[base])
                continue
            }
            val v = ZipInspector.verifyEntry(file, entry) { progress("Verifying ${entry.name}", it, entry.size) }
            if (v.problem != null) problems += PackageProblem(v.problem.message, blocking = true, entryName = entry.name)
            var integrity = if (v.problem == null) Integrity.INTACT else Integrity.CORRUPT
            val declared = compat.imageHashes[base]
            if (declared != null && v.sha256 != null && !declared.equals(v.sha256, ignoreCase = true)) {
                problems += PackageProblem("$base: SHA-256 differs from the hash the package manifest declares", blocking = true, entryName = entry.name)
                integrity = Integrity.CORRUPT
            }
            images += FirmwareImage(base, entry.size, v.sha256, integrity, source, suggest(base), declared, compat.imagePartitions[base])
        }
        images.groupBy { it.name.lowercase() }.filter { it.value.size > 1 }.keys.forEach {
            problems += PackageProblem("Several images are named '$it' in different folders; refusing to guess which is meant", blocking = true, entryName = it)
        }
        if (images.isEmpty()) problems += PackageProblem("The archive contains no .img files; it is not a Fastboot image package", blocking = true)
        val ignored = inspection.entries.filter { it.kind == EntryKind.EXECUTABLE_OR_SCRIPT }.map { it.name }
        val pkgHash = try {
            file.inputStream().use { Sha256.digest(it) { d -> progress("Hashing ${file.name}", d, file.length()) }.first }
        } catch (e: IOException) {
            problems += PackageProblem("Cannot read the archive to hash it: ${e.message}", blocking = true)
            null
        }
        val scripts = LinkedHashMap<String, String>()
        inspection.entries
            .filter { it.kind == EntryKind.EXECUTABLE_OR_SCRIPT && isTextScriptName(it.name) }
            .forEach { e ->
                ZipInspector.readSmallText(file, e, 64 * 1024)?.let { scripts[e.name.substringAfterLast('/')] = it }
            }
        return FirmwarePackage(PackageKind.ZIP, file.name, images, compat, problems, pkgHash, ignored, scripts = scripts)
    }

    // ------------------------------------------------------------------ helpers

    private fun parseCompatibility(texts: Map<String, String>, problems: MutableList<PackageProblem>): FirmwareCompatibility {
        texts["otg-manifest.txt"]?.let {
            try { return FirmwareManifestParser.parseOtgManifest(it) }
            catch (e: ManifestFormatException) { problems += PackageProblem("otg-manifest.txt is invalid: ${e.message}", blocking = true) }
        }
        texts["android-info.txt"]?.let { return FirmwareManifestParser.parseAndroidInfo(it) }
        return FirmwareCompatibility.NONE
    }

    private fun isTextScriptName(name: String): Boolean {
        val low = name.lowercase()
        return low.endsWith(".bat") || low.endsWith(".cmd") || low.endsWith(".sh")
    }

    private fun suggest(fileName: String): String? {
        val n = fileName.removeSuffix(".img").removeSuffix(".IMG")
        return n.takeIf { FastbootClient.isValidPartitionName(it) }
    }

    private fun hashImage(
        src: ImageSource,
        declaredSha: String?,
        declaredPartition: String?,
        problems: MutableList<PackageProblem>,
        progress: LoadProgress,
    ): FirmwareImage {
        var sha: String? = null
        var integrity = Integrity.CORRUPT
        try {
            src.open().use { input ->
                val (h, n) = Sha256.digest(input) { progress("Hashing ${src.name}", it, src.size) }
                when {
                    n == 0L -> problems += PackageProblem("${src.name} is empty", blocking = true, entryName = src.name)
                    n != src.size -> problems += PackageProblem("${src.name}: read $n bytes but size is ${src.size}", blocking = true, entryName = src.name)
                    n > MAX_IMAGE_BYTES -> problems += PackageProblem("${src.name} is larger than 32 GiB and exceeds the safety limit", blocking = true, entryName = src.name)
                    else -> { sha = h; integrity = Integrity.INTACT }
                }
            }
        } catch (e: IOException) {
            problems += PackageProblem("${src.name} cannot be read: ${e.message}", blocking = true, entryName = src.name)
        }
        if (declaredSha != null && sha != null && !declaredSha.equals(sha, ignoreCase = true)) {
            problems += PackageProblem("${src.name}: SHA-256 differs from the hash the package manifest declares", blocking = true, entryName = src.name)
            integrity = Integrity.CORRUPT
        }
        return FirmwareImage(src.name, src.size, sha, integrity, src, suggest(src.name), declaredSha, declaredPartition)
    }
}

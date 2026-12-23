package com.example.otgfastbootflasher.core.firmware

import com.example.otgfastbootflasher.core.device.PartitionClasses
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
    private const val MAX_MTK_XML_BYTES = 512 * 1024
    private const val MAX_DIR_DEPTH = 2
    private const val MAX_DIR_FILES = 2000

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
        // Bounded walk up to depth 2 (e.g. ROM/image/*.img, ROM/image/download_agent/flash.xml, ROM/optional/*.zip).
        // Symbolic links are skipped at every level so a directory cannot point outside itself.
        val files = ArrayList<Pair<File, String>>()
        fun walk(current: File, depth: Int, parentName: String?) {
            if (files.size >= MAX_DIR_FILES) return
            val listed = current.listFiles() ?: return
            for (child in listed.sortedBy { it.name }) {
                if (files.size >= MAX_DIR_FILES) return
                if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                if (child.isFile) {
                    val rel = if (parentName == null) child.name else "$parentName/${child.name}"
                    files += child to rel
                } else if (child.isDirectory && depth < MAX_DIR_DEPTH) {
                    val rel = if (parentName == null) child.name else "$parentName/${child.name}"
                    walk(child, depth + 1, rel)
                }
            }
        }
        walk(dir, 0, null)

        val images = files
            .filter { (f, _) -> ZipInspector.classify(f.name) == EntryKind.IMAGE }
            .sortedBy { (f, _) -> f.name }
            .map { (f, _) -> FileImageSource(f) }
        val texts = HashMap<String, String>()
        files.filter { (f, _) -> ZipInspector.classify(f.name) in setOf(EntryKind.ANDROID_INFO, EntryKind.OTG_MANIFEST) && f.length() <= 64 * 1024 }
            .forEach { (f, _) -> texts[f.name.lowercase()] = f.readText() }
        val ignored = files.filter { (f, _) -> ZipInspector.classify(f.name) == EntryKind.EXECUTABLE_OR_SCRIPT }.map { (f, _) -> f.name }
        val scripts = LinkedHashMap<String, String>()
        files.filter { (f, _) -> ZipInspector.classify(f.name) == EntryKind.EXECUTABLE_OR_SCRIPT && f.length() <= 64 * 1024 && isTextScriptName(f.name) }
            .forEach { (f, _) -> scripts[f.name] = f.readText() }
        val scatterFiles = LinkedHashMap<String, String>()
        files.filter { (f, _) -> ZipInspector.classify(f.name) == EntryKind.MTK_XML && f.length() <= MAX_MTK_XML_BYTES }
            .forEach { (f, _) -> scatterFiles[f.name] = f.readText() }
        val optionalZips = files
            .filter { (f, rel) -> f.name.lowercase().endsWith(".zip") && (rel.contains('/') || f.name.lowercase().contains("dfe")) }
            .map { (_, rel) -> rel }
            .distinct()
        return loadSources(dir.name, PackageKind.DIRECTORY, images, texts, ignored, progress, scripts, scatterFiles, optionalZips)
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
        scatterFiles: Map<String, String> = emptyMap(),
        optionalRecoveryZips: List<String> = emptyList(),
    ): FirmwarePackage {
        val problems = ArrayList<PackageProblem>()
        val compat = parseCompatibility(textFiles, problems)
        val hashed = sources.map { hashImage(it, compat.imageHashes[it.name], compat.imagePartitions[it.name], problems, progress) }
        val images = resolveDuplicateImages(hashed, scatterFiles, problems, fromFolders = kind == PackageKind.DIRECTORY)
        if (images.isEmpty()) problems += PackageProblem("No .img files found", blocking = true)
        val packageHash = if (kind == PackageKind.SINGLE_IMAGE) images.singleOrNull()?.sha256 else null
        return FirmwarePackage(
            kind = kind,
            label = label,
            images = images,
            compatibility = compat,
            problems = problems,
            packageSha256 = packageHash,
            ignoredExecutables = ignoredExecutables,
            scripts = scripts,
            scatterFiles = scatterFiles,
            optionalRecoveryZips = optionalRecoveryZips,
        )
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
        val scatterFiles = LinkedHashMap<String, String>()
        inspection.entries
            .filter { it.kind == EntryKind.MTK_XML }
            .forEach { e ->
                ZipInspector.readSmallText(file, e, MAX_MTK_XML_BYTES)?.let { scatterFiles[e.name.substringAfterLast('/')] = it }
            }
        val resolvedImages = resolveDuplicateImages(images, scatterFiles, problems, fromFolders = true)
        if (resolvedImages.isEmpty()) problems += PackageProblem("The archive contains no .img files; it is not a Fastboot image package", blocking = true)
        val optionalZips = inspection.entries
            .filter { e ->
                val low = e.name.lowercase()
                low.endsWith(".zip") && (low.contains("optional/") || low.contains("dfe"))
            }
            .map { it.name }
            .distinct()
        return FirmwarePackage(
            kind = PackageKind.ZIP,
            label = file.name,
            images = resolvedImages,
            compatibility = compat,
            problems = problems,
            packageSha256 = pkgHash,
            ignoredExecutables = ignored,
            scripts = scripts,
            scatterFiles = scatterFiles,
            optionalRecoveryZips = optionalZips,
        )
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Resolves duplicate `.img` basenames across subfolders:
     * 1. Identical copies (all [Integrity.INTACT] with the same SHA-256) are deduplicated with a non-blocking note.
     * 2. Conflicting copies of an unused/non-flashable image inside a valid MediaTek scatter ROM package (for example,
     *    multiple `misc_clearbcb.img` helper files in different subfolders) are excluded with a non-blocking warning
     *    so they can never be selected or flashed while the real ROM images proceed cleanly.
     * 3. Any other conflicting duplicate (including any flashable scatter image or non-scatter package) remains blocking.
     */
    private fun resolveDuplicateImages(
        images: List<FirmwareImage>,
        scatterFiles: Map<String, String>,
        problems: MutableList<PackageProblem>,
        fromFolders: Boolean,
    ): List<FirmwareImage> {
        val grouped = LinkedHashMap<String, MutableList<FirmwareImage>>()
        for (img in images) {
            grouped.getOrPut(img.name.lowercase()) { ArrayList() }.add(img)
        }
        if (grouped.values.none { it.size > 1 }) return images

        val scatterSafeImages = collectSafeScatterImageNames(scatterFiles)
        val out = ArrayList<FirmwareImage>(images.size)
        for ((lowerName, group) in grouped) {
            if (group.size == 1) {
                out += group.first()
                continue
            }
            val hashes = group.map { it.sha256?.lowercase() }.toSet()
            val allIdenticalIntact = group.all { it.integrity == Integrity.INTACT } &&
                hashes.size == 1 && hashes.first() != null
            if (allIdenticalIntact) {
                out += group.first()
                problems += PackageProblem(
                    "Duplicate identical copy of '${group.first().name}' ignored (same SHA-256)",
                    blocking = false,
                    entryName = lowerName,
                )
                continue
            }
            if (scatterSafeImages != null && lowerName !in scatterSafeImages) {
                problems += PackageProblem(
                    "Ignored ambiguous unused duplicate '${group.first().name}' (different copies in multiple folders; not a flashable scatter ROM image)",
                    blocking = false,
                    entryName = lowerName,
                )
                continue
            }
            out += group
            val where = if (fromFolders) " in different folders" else ""
            problems += PackageProblem(
                "Several images are named '$lowerName'$where; refusing to guess which is meant",
                blocking = true,
                entryName = lowerName,
            )
        }
        return out
    }

    /**
     * Returns the set of lowercase image filenames referenced by flashable (non-factory/non-critical) entries in any
     * valid MTK scatter XML inside [scatterFiles], or `null` if no valid scatter XML is present.
     */
    private fun collectSafeScatterImageNames(scatterFiles: Map<String, String>): Set<String>? {
        if (scatterFiles.isEmpty()) return null
        var parsedAny = false
        val names = HashSet<String>()
        for ((fileName, xmlText) in scatterFiles) {
            if (!MtkScatterParser.isScatterFileName(fileName)) continue
            val scatter = MtkScatterParser.parseScatterXml(fileName, xmlText) ?: continue
            parsedAny = true
            for (entry in scatter.partitions) {
                if (!entry.isDownload || entry.fileName.isBlank() || entry.fileName.equals("NONE", ignoreCase = true)) {
                    continue
                }
                val base = PartitionClasses.base(entry.partitionName.lowercase())
                if (base in MtkScatterParser.NEVER_AUTO_FLASH_BASES || PartitionClasses.isCritical(base)) {
                    continue
                }
                val token = entry.fileName.replace('\\', '/').substringAfterLast('/').lowercase()
                names += token
                if (!token.endsWith(".img")) names += "$token.img"
                names += "$base.img"
                names += "${entry.partitionName.lowercase()}.img"
            }
        }
        return if (parsedAny) names else null
    }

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

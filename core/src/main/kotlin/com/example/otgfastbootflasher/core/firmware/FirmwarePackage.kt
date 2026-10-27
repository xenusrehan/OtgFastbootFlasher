package com.example.otgfastbootflasher.core.firmware

enum class PackageKind { SINGLE_IMAGE, ZIP, DIRECTORY }
enum class Integrity { INTACT, CORRUPT, NOT_CHECKED }

data class PackageProblem(val message: String, val blocking: Boolean, val entryName: String? = null)

data class FirmwareImage(
    val name: String,
    val size: Long,
    /** SHA-256 computed by streaming the image or verified from the payload manifest; null if it could not be read completely. */
    val sha256: String?,
    val integrity: Integrity,
    val source: ImageSource,
    /** A guess derived from the file name. It is only a suggestion: the user must confirm the mapping. */
    val suggestedPartition: String?,
    /** Hash the package itself declares for this image (OTG manifest or payload manifest), if any. */
    val declaredSha256: String?,
    val declaredPartition: String?,
)

data class FirmwarePackage(
    val kind: PackageKind,
    val label: String,
    val images: List<FirmwareImage>,
    val compatibility: FirmwareCompatibility,
    val problems: List<PackageProblem>,
    /** SHA-256 of the selected file (single image or ZIP); null for directories. This is what a reference checksum is compared with. */
    val packageSha256: String?,
    /** Entries that were listed but are never executed (scripts, binaries). */
    val ignoredExecutables: List<String>,
    /** Base partition names declared as dynamic/logical inside `super` (from payload.bin metadata), if known. */
    val logicalPartitions: Set<String> = emptySet(),
) {
    val hasBlockingProblems: Boolean get() = problems.any { it.blocking }
    fun image(name: String): FirmwareImage? = images.firstOrNull { it.name == name }
}

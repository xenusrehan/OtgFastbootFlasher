package com.example.otgfastbootflasher.firmware

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.example.otgfastbootflasher.core.firmware.BoundedIo
import com.example.otgfastbootflasher.core.firmware.EntryKind
import com.example.otgfastbootflasher.core.firmware.FirmwareLoader
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage
import com.example.otgfastbootflasher.core.firmware.ImageSource
import com.example.otgfastbootflasher.core.firmware.PackageKind
import com.example.otgfastbootflasher.core.firmware.PayloadBinExtractor
import com.example.otgfastbootflasher.core.firmware.RecoveryPackage
import com.example.otgfastbootflasher.core.firmware.RecoveryZipLoader
import com.example.otgfastbootflasher.core.firmware.ZipInspector
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.UUID

class ImportException(message: String) : Exception(message)

/** An image read straight from a Storage Access Framework document, streamed on demand (never loaded into memory). */
class UriImageSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val name: String,
    override val size: Long,
) : ImageSource {
    override fun open(): InputStream = resolver.openInputStream(uri) ?: throw FileNotFoundException("Cannot open $name")
}

/**
 * Brings user-selected firmware into the core loader. Nothing is executed.
 *
 * For OTA ZIPs that contain `payload.bin`, `payload.bin` is streamed directly out of the selected document URI in one
 * pass (computing the outer ZIP SHA-256 on the fly without copying the outer `.zip` to disk), and partition images are
 * staged one at a time on demand during flashing (Approach 2).
 */
class FirmwareImporter(private val app: Application) {
    private val resolver: ContentResolver get() = app.contentResolver
    private val cacheDir: File get() = File(app.cacheDir, "firmware").also { it.mkdirs() }
    private val sideloadCacheDir: File get() = File(app.cacheDir, "sideload").also { it.mkdirs() }

    fun clearTemporaryFiles() {
        cacheDir.listFiles()?.forEach { child -> if (child.isDirectory) child.deleteRecursively() else child.delete() }
        clearRecoveryFiles()
    }

    fun clearRecoveryFiles() {
        sideloadCacheDir.listFiles()?.forEach { child -> if (child.isDirectory) child.deleteRecursively() else child.delete() }
    }

    fun temporaryBytes(): Long =
        cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } +
            sideloadCacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun loadImage(uri: Uri, progress: (String, Long, Long) -> Unit): FirmwarePackage {
        val (name, size) = describe(uri)
        if (size <= 0) throw ImportException("The selected file reports no size or is empty")
        val source = UriImageSource(resolver, uri, name, size)
        return FirmwareLoader.loadSources(name, PackageKind.SINGLE_IMAGE, listOf(source), emptyMap(), emptyList(), progress)
    }

    fun loadZip(uri: Uri, progress: (String, Long, Long) -> Unit): FirmwarePackage {
        cacheDir.listFiles()?.forEach { child -> if (child.isDirectory) child.deleteRecursively() else child.delete() }
        val (name, size) = describe(uri)
        if (size > 0) {
            val free = StatFs(cacheDir.path).availableBytes
            if (free < size + FREE_SPACE_MARGIN) {
                throw ImportException(
                    "Not enough free storage to stage this archive (needs about ${(size + FREE_SPACE_MARGIN) / (1 shl 20)} MiB, ${free / (1 shl 20)} MiB free)",
                )
            }
        }

        // First try streaming payload.bin directly from the selected ZIP URI without copying the outer .zip to disk.
        val payloadFile = File(cacheDir, "payload-${UUID.randomUUID()}.bin")
        val stagingDir = File(cacheDir, "payload-stage-${UUID.randomUUID()}")
        val streamedPayload = try {
            val stream = resolver.openInputStream(uri) ?: throw ImportException("Cannot open the selected file")
            stream.use { ins -> PayloadBinExtractor.extractPayloadFromZipStream(ins, size, payloadFile, progress) }
        } catch (e: PayloadBinExtractor.PayloadException) {
            payloadFile.delete()
            stagingDir.deleteRecursively()
            throw ImportException("Could not extract payload.bin safely: ${e.message}")
        } catch (e: ImportException) {
            payloadFile.delete()
            stagingDir.deleteRecursively()
            throw e
        } catch (e: Exception) {
            payloadFile.delete()
            stagingDir.deleteRecursively()
            throw ImportException("Could not read archive: ${e.message ?: e.javaClass.simpleName}")
        }

        if (streamedPayload.first) {
            try {
                return FirmwareLoader.loadPayload(
                    label = name,
                    payloadFile = payloadFile,
                    stagingDirectory = stagingDir,
                    packageSha256 = streamedPayload.second,
                    progress = progress,
                )
            } catch (e: Exception) {
                payloadFile.delete()
                stagingDir.deleteRecursively()
                if (e is ImportException) throw e
                throw ImportException("Could not inspect payload.bin safely: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        // Standard Fastboot .img ZIP: copy once for random-access ZipFile inspection.
        val target = File(cacheDir, UUID.randomUUID().toString() + ".zip") // random name: archive entry names are never used as paths
        try {
            val input = resolver.openInputStream(uri) ?: throw ImportException("Cannot open the selected file")
            input.use { ins ->
                target.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        total += n
                        progress("Copying $name", total, size)
                    }
                }
            }
        } catch (e: IOException) {
            target.delete()
            throw ImportException("Could not copy the archive: ${e.message}")
        }
        val pkg = FirmwareLoader.loadZip(target, progress)
        // Re-label with the user's file name instead of the random temporary name.
        return FirmwarePackage(pkg.kind, name, pkg.images, pkg.compatibility, pkg.problems, pkg.packageSha256, pkg.ignoredExecutables)
    }

    /**
     * Copies a user-selected recovery-flashable ROM ZIP into app-private cache (so `sideload-host` can serve blocks via
     * random access), inspects its recovery metadata (`META-INF/com/android/metadata`, `updater-script`, `payload.bin`),
     * and computes its full SHA-256.
     */
    fun loadRecoveryZip(uri: Uri, progress: (String, Long, Long) -> Unit): RecoveryPackage {
        clearRecoveryFiles()
        val (name, size) = describe(uri)
        if (size > 0) {
            val free = StatFs(sideloadCacheDir.path).availableBytes
            if (free < size + FREE_SPACE_MARGIN) {
                throw ImportException(
                    "Not enough free storage to stage this ROM ZIP for sideload (needs about ${(size + FREE_SPACE_MARGIN) / (1 shl 20)} MiB, ${free / (1 shl 20)} MiB free)",
                )
            }
        }
        val target = File(sideloadCacheDir, UUID.randomUUID().toString() + ".zip")
        try {
            val input = resolver.openInputStream(uri) ?: throw ImportException("Cannot open the selected ROM ZIP")
            input.use { ins ->
                target.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        total += n
                        progress("Copying $name", total, size)
                    }
                }
            }
        } catch (e: IOException) {
            target.delete()
            throw ImportException("Could not copy the ROM ZIP: ${e.message}")
        }
        return RecoveryZipLoader.load(target, name, progress)
    }

    fun loadDirectory(treeUri: Uri, progress: (String, Long, Long) -> Unit): FirmwarePackage {
        val dir = DocumentFile.fromTreeUri(app, treeUri) ?: throw ImportException("Cannot open the selected folder")
        if (!dir.isDirectory) throw ImportException("The selection is not a folder")
        val images = ArrayList<ImageSource>()
        val texts = HashMap<String, String>()
        val ignored = ArrayList<String>()
        // Direct children only. Names come from the document provider and are used only as labels.
        for (child in dir.listFiles()) {
            if (!child.isFile) continue
            val childName = child.name ?: continue
            when (ZipInspector.classify(childName)) {
                EntryKind.IMAGE -> images += UriImageSource(resolver, child.uri, childName, child.length())
                EntryKind.ANDROID_INFO, EntryKind.OTG_MANIFEST ->
                    if (child.length() <= 64 * 1024) {
                        resolver.openInputStream(child.uri)?.use { texts[childName.lowercase()] = String(BoundedIo.readAtMost(it, 64 * 1024), Charsets.UTF_8) }
                    }
                EntryKind.EXECUTABLE_OR_SCRIPT -> ignored += childName
                EntryKind.OTHER -> Unit
            }
        }
        images.sortBy { it.name }
        return FirmwareLoader.loadSources(dir.name ?: "folder", PackageKind.DIRECTORY, images, texts, ignored, progress)
    }

    private fun describe(uri: Uri): Pair<String, Long> {
        var name = "firmware"
        var size = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        }
        return name to size
    }

    private companion object { const val FREE_SPACE_MARGIN = 64L * 1024 * 1024 }
}

package com.example.otgfastbootflasher.core.firmware

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PayloadBinExtractorTest {
    @Test fun extractsAFullReplacePartitionAndVerifiesHash() {
        val root = Files.createTempDirectory("payload-test").toFile()
        try {
            val raw = ByteArray(4096) { (it % 251).toByte() }
            val payload = File(root, "payload.bin")
            payload.writeBytes(buildPayload(operationType = 0, rawData = raw))
            val output = File(root, "out")
            val result = PayloadBinExtractor.extract(payload, output)
            assertEquals(listOf("boot"), result.partitions.map { it.name })
            assertEquals(4096L, result.partitions.single().size)
            assertArrayEquals(raw, result.partitions.single().image.readBytes())
            assertEquals(Hex.encode(MessageDigest.getInstance("SHA-256").digest(raw)), result.partitions.single().sha256)
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsDeltaOperationBeforeCreatingImages() {
        val root = Files.createTempDirectory("payload-delta-test").toFile()
        try {
            val payload = File(root, "payload.bin")
            payload.writeBytes(buildPayload(operationType = 4, rawData = ByteArray(4096)))
            val output = File(root, "out")
            val ex = assertThrows(PayloadBinExtractor.PayloadException::class.java) {
                PayloadBinExtractor.extract(payload, output)
            }
            assertEquals(true, ex.message!!.contains("unsupported/delta operation"))
            assertEquals(false, output.listFiles()?.any { it.extension == "img" } == true)
        } finally { root.deleteRecursively() }
    }

    @Test fun inspectReadsManifestHashesAndDynamicPartitionMetadataWithoutWritingImages() {
        val root = Files.createTempDirectory("payload-inspect-test").toFile()
        try {
            val bootBytes = ByteArray(4096) { (it * 3).toByte() }
            val sysBytes = ByteArray(4096) { (it * 7).toByte() }
            val payload = File(root, "payload.bin")
            payload.writeBytes(
                buildMultiPartitionPayload(
                    partitions = listOf("boot" to bootBytes, "system" to sysBytes, "my_stock" to sysBytes),
                    dynamicPartitions = listOf("system", "my_stock"),
                    includeManifestHash = true,
                ),
            )
            val inspection = PayloadBinExtractor.inspect(payload)
            assertEquals(listOf("boot", "system", "my_stock"), inspection.partitions.map { it.name })
            assertEquals(setOf("system", "my_stock"), inspection.logicalPartitions)
            val bootHash = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bootBytes))
            assertEquals(bootHash, inspection.partitions.first { it.name == "boot" }.manifestSha256)
            assertFalse(inspection.partitions.first { it.name == "boot" }.isLogical)
            assertTrue(inspection.partitions.first { it.name == "system" }.isLogical)
            assertTrue(inspection.partitions.first { it.name == "my_stock" }.isLogical)
        } finally { root.deleteRecursively() }
    }

    @Test fun onDemandPayloadStagingKeepsAtMostOnePartitionImageOnDiskAtATime() {
        val root = Files.createTempDirectory("payload-stage-test").toFile()
        try {
            val bootBytes = ByteArray(4096) { (it + 1).toByte() }
            val sysBytes = ByteArray(8192) { (it + 5).toByte() }
            val payload = File(root, "payload.bin")
            payload.writeBytes(
                buildMultiPartitionPayload(
                    partitions = listOf("boot" to bootBytes, "system" to sysBytes),
                    dynamicPartitions = listOf("system"),
                    includeManifestHash = true,
                ),
            )
            val staging = File(root, "stage")
            val pkg = FirmwareLoader.loadPayload("ota.zip", payload, staging, packageSha256 = "a".repeat(64))
            assertEquals("no .img files should exist right after manifest indexing", 0, staging.listFiles()?.count { it.extension == "img" } ?: 0)
            assertEquals(setOf("system"), pkg.logicalPartitions)

            val bootImg = pkg.image("boot.img")!!
            assertArrayEquals(bootBytes, bootImg.source.open().use { it.readBytes() })
            assertEquals(listOf("boot.img"), staging.listFiles()?.filter { it.extension == "img" }?.map { it.name }.orEmpty())

            val sysImg = pkg.image("system.img")!!
            assertArrayEquals(sysBytes, sysImg.source.open().use { it.readBytes() })
            assertEquals(
                "staging system.img must evict boot.img so only one partition image exists on disk",
                listOf("system.img"),
                staging.listFiles()?.filter { it.extension == "img" }?.map { it.name }.orEmpty(),
            )

            (sysImg.source as PayloadPartitionImageSource).evictStaged()
            assertEquals(0, staging.listFiles()?.count { it.extension == "img" } ?: 0)
        } finally { root.deleteRecursively() }
    }

    @Test fun streamsPayloadFromZipAndComputesExactOuterZipSha256InSinglePass() {
        val root = Files.createTempDirectory("payload-zip-stream").toFile()
        try {
            val raw = ByteArray(4096) { (it * 13).toByte() }
            val payloadBytes = buildPayload(operationType = 0, rawData = raw)
            val zipBytes = ByteArrayOutputStream().also { bos ->
                ZipOutputStream(bos).use { zos ->
                    zos.putNextEntry(ZipEntry("META-INF/com/android/metadata"))
                    zos.write("post-build=test\n".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("payload.bin"))
                    zos.write(payloadBytes)
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("payload_properties.txt"))
                    zos.write("FILE_HASH=abc\n".toByteArray())
                    zos.closeEntry()
                }
            }.toByteArray()
            val expectedZipHash = Hex.encode(MessageDigest.getInstance("SHA-256").digest(zipBytes))
            val outPayload = File(root, "streamed-payload.bin")
            val (found, actualZipHash) = PayloadBinExtractor.extractPayloadFromZipStream(
                ByteArrayInputStream(zipBytes),
                zipBytes.size.toLong(),
                outPayload,
            )
            assertTrue(found)
            assertEquals(expectedZipHash, actualZipHash)
            assertArrayEquals(payloadBytes, outPayload.readBytes())
        } finally { root.deleteRecursively() }
    }

    private fun buildPayload(operationType: Int, rawData: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(rawData)
        val extent = message { varintField(1, 0); varintField(2, 1) }
        val op = message {
            varintField(1, operationType)
            bytesField(6, extent)
            varintField(7, 4096)
            varintField(2, 0)
            varintField(3, rawData.size.toLong())
            bytesField(8, digest)
        }
        val info = message { varintField(1, 4096) }
        val partition = message {
            bytesField(1, "boot".toByteArray())
            bytesField(7, info)
            bytesField(8, op)
        }
        val manifest = message {
            varintField(3, 4096)
            bytesField(13, partition)
        }
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.write("CrAU".toByteArray())
            data.writeLong(1L) // payload version 1
            data.writeLong(manifest.size.toLong())
            data.write(manifest)
            data.write(rawData)
        }
        return out.toByteArray()
    }

    private fun buildMultiPartitionPayload(
        partitions: List<Pair<String, ByteArray>>,
        dynamicPartitions: List<String>,
        includeManifestHash: Boolean,
    ): ByteArray {
        val dataBlob = ByteArrayOutputStream()
        val partitionMessages = ArrayList<ByteArray>()
        var currentOffset = 0L
        for ((name, bytes) in partitions) {
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            val blocks = (bytes.size / 4096).toLong()
            val extent = message { varintField(1, 0); varintField(2, blocks) }
            val op = message {
                varintField(1, 0) // REPLACE
                bytesField(6, extent)
                varintField(7, bytes.size.toLong())
                varintField(2, currentOffset)
                varintField(3, bytes.size.toLong())
                bytesField(8, sha)
            }
            val info = message {
                varintField(1, bytes.size.toLong())
                if (includeManifestHash) bytesField(2, sha)
            }
            partitionMessages += message {
                bytesField(1, name.toByteArray())
                bytesField(7, info)
                bytesField(8, op)
            }
            dataBlob.write(bytes)
            currentOffset += bytes.size
        }
        val dynGroup = message {
            bytesField(1, "dynamic_partitions".toByteArray())
            dynamicPartitions.forEach { bytesField(3, it.toByteArray()) }
        }
        val dynMeta = message {
            bytesField(1, dynGroup)
        }
        val manifest = message {
            varintField(3, 4096)
            partitionMessages.forEach { bytesField(13, it) }
            if (dynamicPartitions.isNotEmpty()) bytesField(15, dynMeta)
        }
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.write("CrAU".toByteArray())
            data.writeLong(2L) // payload version 2
            data.writeLong(manifest.size.toLong())
            data.writeInt(0) // metadata signature size
            data.write(manifest)
            data.write(dataBlob.toByteArray())
        }
        return out.toByteArray()
    }

    private fun message(block: ProtoBuilder.() -> Unit): ByteArray = ProtoBuilder().apply(block).bytes()

    private class ProtoBuilder {
        private val out = ByteArrayOutputStream()
        fun varintField(field: Int, value: Int) = varintField(field, value.toLong())
        fun varintField(field: Int, value: Long) {
            writeVarint((field.toLong() shl 3))
            writeVarint(value)
        }
        fun bytesField(field: Int, value: ByteArray) {
            writeVarint((field.toLong() shl 3) or 2L)
            writeVarint(value.size.toLong())
            out.write(value)
        }
        fun bytes(): ByteArray = out.toByteArray()
        private fun writeVarint(value: Long) {
            var v = value
            while (v and -128L != 0L) { out.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 }
            out.write(v.toInt())
        }
    }
}

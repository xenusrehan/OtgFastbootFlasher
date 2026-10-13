package com.example.otgfastbootflasher.core.firmware

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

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

    private fun buildPayload(operationType: Int, rawData: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(rawData)
        val extent = message { varintField(1, 0); varintField(2, 1) }
        val op = message {
            varintField(1, operationType)
            bytesField(4, extent)
            varintField(5, 4096)
            varintField(6, 0)
            varintField(7, rawData.size.toLong())
            bytesField(8, digest)
        }
        val info = message { varintField(1, 4096) }
        val partition = message {
            bytesField(1, "boot".toByteArray())
            bytesField(2, info)
            bytesField(4, op)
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

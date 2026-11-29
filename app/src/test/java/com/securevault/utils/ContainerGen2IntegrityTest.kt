package com.securevault.utils

import com.securevault.crypto.CryptoManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContainerGen2IntegrityTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun createStoredZip(): ByteArray {
        val content = ByteArray(2 * 1024 * 1024 + 123)
        java.util.Random(42L).nextBytes(content)

        val crc = CRC32().apply { update(content) }.value
        val output = ByteArrayOutputStream()

        ZipOutputStream(output).use { zip ->
            val entry = ZipEntry("payload.bin")
            entry.method = ZipEntry.STORED
            entry.size = content.size.toLong()
            entry.compressedSize = content.size.toLong()
            entry.crc = crc

            zip.putNextEntry(entry)
            zip.write(content)
            zip.closeEntry()
        }

        return output.toByteArray()
    }

    private fun encryptGen2Chunks(
        plaintext: ByteArray,
        key: javax.crypto.SecretKey
    ): List<ByteArray> {
        val records = mutableListOf<ByteArray>()
        val random = SecureRandom()
        val chunkSize = 1024 * 1024

        var offset = 0
        while (offset < plaintext.size) {
            val length = minOf(chunkSize, plaintext.size - offset)
            val iv = ByteArray(12)
            random.nextBytes(iv)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                key,
                GCMParameterSpec(128, iv)
            )

            val encrypted = cipher.doFinal(plaintext, offset, length)
            val record = ByteArrayOutputStream()

            val size = encrypted.size
            record.write(byteArrayOf(
                (size ushr 24).toByte(),
                (size ushr 16).toByte(),
                (size ushr 8).toByte(),
                size.toByte()
            ))
            record.write(iv)
            record.write(encrypted)

            records.add(record.toByteArray())
            offset += length
        }

        return records
    }

    @Test
    fun gen2MissingFinalChunk_isRejectedAsIncompleteZip() {
        val zipBytes = createStoredZip()
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val records = encryptGen2Chunks(zipBytes, key)

        assertTrue("ZIP must span multiple Gen2 chunks", records.size >= 2)

        // Simulasikan file Gen2 yang kehilangan satu chunk utuh di bagian akhir.
        val truncatedEncrypted = ByteArrayOutputStream()
        records.dropLast(1).forEach(truncatedEncrypted::write)

        val decrypted = ByteArrayOutputStream()
        val legacyDecryptAccepted = CryptoManager.decryptStream(
            key,
            ByteArrayInputStream(truncatedEncrypted.toByteArray()),
            decrypted
        )

        // Gen2 memang tidak memiliki authenticated final record.
        assertTrue("Legacy decrypt should accept complete authenticated chunks",
            legacyDecryptAccepted)

        val destination = temporaryFolder.newFolder("gen2-output")

        var rejected = false
        try {
            ZipArchiveIntegrity.extract(
                File.createTempFile("gen2-truncated-", ".zip", temporaryFolder.root)
                    .apply { writeBytes(decrypted.toByteArray()) },
                destination
            )
        } catch (_: IOException) {
            rejected = true
        }

        assertTrue("Incomplete ZIP must be rejected", rejected)
        assertFalse(
            "Incomplete archive must not publish extracted content",
            File(destination, "payload.bin").exists()
        )
    }
}

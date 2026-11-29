package com.securevault.utils

import com.securevault.crypto.CryptoStreamV3
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContainerEngineFailureTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun createEncryptedContainer(
        payload: ByteArray,
        password: String
    ): File {
        val file = File(temporaryFolder.root, "test.svct")

        FileOutputStream(file).use { output ->
            CryptoStreamV3.encrypt(
                CryptoStreamV3.Format.CONTAINER,
                password.toCharArray(),
                ByteArrayInputStream(payload),
                output
            )
        }

        return file
    }

    private fun assertNoPartialExtraction(destination: File) {
        assertFalse("Destination must not be published", destination.exists())

        val leftovers = temporaryFolder.root.listFiles().orEmpty()
            .filter {
                it.name.startsWith(".${destination.name}.unpack-") ||
                    it.name.startsWith("svct-unpack-")
            }

        assertTrue("Temporary extraction files must be cleaned", leftovers.isEmpty())
    }

    @Test
    fun wrongPassword_doesNotCreateDestinationOrLeaveTemporaryFiles() =
        runBlocking {
            val source = createEncryptedContainer(
                "valid container payload".toByteArray(),
                "correct-password"
            )
            val destination = File(temporaryFolder.root, "wrong-password-output")

            val result = ContainerEngine.unpackContainer(
                source,
                destination,
                "wrong-password"
            )

            assertFalse(result)
            assertNoPartialExtraction(destination)
        }

    @Test
    fun corruptedCiphertext_doesNotCreateDestinationOrLeaveTemporaryFiles() =
        runBlocking {
            val source = createEncryptedContainer(
                "authenticated container payload".toByteArray(),
                "test-password"
            )

            val bytes = source.readBytes()
            bytes[bytes.lastIndex] =
                (bytes.last().toInt() xor 1).toByte()
            source.writeBytes(bytes)

            val destination = File(temporaryFolder.root, "corrupt-output")

            val result = ContainerEngine.unpackContainer(
                source,
                destination,
                "test-password"
            )

            assertFalse(result)
            assertNoPartialExtraction(destination)
        }

    @Test
    fun authenticatedButInvalidZip_doesNotPublishDestination() =
        runBlocking {
            val source = createEncryptedContainer(
                "this is not a ZIP archive".toByteArray(),
                "test-password"
            )
            val destination = File(temporaryFolder.root, "invalid-zip-output")

            val result = ContainerEngine.unpackContainer(
                source,
                destination,
                "test-password"
            )

            assertFalse(result)
            assertNoPartialExtraction(destination)
        }
}

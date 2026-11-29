package com.securevault.utils

import java.io.File
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileIntegrityTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun sha256_matchesKnownDigest() {
        val digest = FileIntegrity.sha256(
            ByteArrayInputStream("abc".toByteArray())
        )

        val actual = digest.joinToString("") { "%02x".format(it) }

        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            actual
        )
    }

    @Test
    fun sameContent_returnsTrueForIdenticalFiles() {
        val first = File(temporaryFolder.root, "first.bin")
        val second = File(temporaryFolder.root, "second.bin")
        val content = ByteArray(16384) { (it % 251).toByte() }

        first.writeBytes(content)
        second.writeBytes(content.copyOf())

        assertTrue(FileIntegrity.sameContent(first, second))
    }

    @Test
    fun sameContent_returnsFalseForDifferentContentWithSameLength() {
        val first = File(temporaryFolder.root, "first.bin")
        val second = File(temporaryFolder.root, "second.bin")

        first.writeBytes("secure-vault-A".toByteArray())
        second.writeBytes("secure-vault-B".toByteArray())

        assertFalse(FileIntegrity.sameContent(first, second))
    }

    @Test
    fun sameContent_returnsFalseForDifferentLengths() {
        val first = File(temporaryFolder.root, "first.bin")
        val second = File(temporaryFolder.root, "second.bin")

        first.writeBytes("short".toByteArray())
        second.writeBytes("longer-content".toByteArray())

        assertFalse(FileIntegrity.sameContent(first, second))
    }

    @Test
    fun sameContent_returnsFalseForMissingFile() {
        val existing = File(temporaryFolder.root, "existing.bin")
        val missing = File(temporaryFolder.root, "missing.bin")
        existing.writeBytes("payload".toByteArray())

        assertFalse(FileIntegrity.sameContent(existing, missing))
    }
}

package com.securevault.utils

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

object FileIntegrity {

    fun sha256(file: File): ByteArray {
        return FileInputStream(file).use { input ->
            sha256(input)
        }
    }

    // The caller owns the stream lifecycle.
    fun sha256(input: InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)

        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }

        return digest.digest()
    }

    fun sameContent(first: File, second: File): Boolean {
        if (!first.isFile || !second.isFile ||
            first.length() != second.length()
        ) {
            return false
        }

        return try {
            sha256(first).contentEquals(sha256(second))
        } catch (_: Exception) {
            false
        }
    }
}

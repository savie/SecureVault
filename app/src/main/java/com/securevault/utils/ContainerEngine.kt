package com.securevault.utils

import android.system.Os
import com.securevault.crypto.CryptoManager
import com.securevault.crypto.CryptoStreamV3
import com.securevault.fs.FileAccessManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ContainerEngine {
    private val MAGIC_V1 = "SVC1".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V2 = "SVC2".toByteArray(Charsets.US_ASCII)
    private const val SALT_LENGTH = 16
    private const val HEADER_SIZE = 4 + SALT_LENGTH

    suspend fun packFolder(
        sourceFolder: File,
        destContainer: File,
        password: String,
        onDiagnostic: ((String, String) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        fun report(event: String, detail: String = "") {
            try {
                onDiagnostic?.invoke(event, detail)
            } catch (_: Exception) {
                // Diagnostic callback must never interrupt container packing.
            }
        }

        val parent = destContainer.parentFile ?: run {
            report("PACK_PARENT_MISSING")
            return@withContext false
        }

        if (!sourceFolder.isDirectory) {
            report("PACK_SOURCE_NOT_DIRECTORY")
            return@withContext false
        }

        if (!parent.exists() && !parent.mkdirs()) {
            report("PACK_PARENT_CREATE_FAILED")
            return@withContext false
        }

        var tempZip: File? = null
        var encryptedTemp: File? = null
        var verifyZip: File? = null

        try {
            tempZip = File.createTempFile("svct-source-", ".zip", parent)
            encryptedTemp = File.createTempFile("svct-encrypted-", ".tmp", parent)
            verifyZip = File.createTempFile("svct-verify-", ".zip", parent)

            zipFolder(sourceFolder, tempZip)

            if (!tempZip.isFile || tempZip.length() <= 0L) {
                report("PACK_EMPTY_ARCHIVE")
                return@withContext false
            }

            val passwordChars = password.toCharArray()

            try {
                FileOutputStream(encryptedTemp).use { output ->
                    FileInputStream(tempZip).use { input ->
                        CryptoStreamV3.encrypt(
                            CryptoStreamV3.Format.CONTAINER,
                            passwordChars,
                            input,
                            output
                        )
                    }
                    output.fd.sync()
                }
            } finally {
                passwordChars.fill('\u0000')
            }

            // Verify the entire authenticated V3 stream before replacement.
            val verifyPassword = password.toCharArray()
            val verified = try {
                FileInputStream(encryptedTemp).use { input ->
                    FileOutputStream(verifyZip).use { output ->
                        CryptoStreamV3.decrypt(
                            CryptoStreamV3.Format.CONTAINER,
                            verifyPassword,
                            input,
                            output
                        )
                    }
                }
            } finally {
                verifyPassword.fill('\u0000')
            }

            if (!verified || !verifyZip.isFile) {
                report("PACK_VERIFY_FAILED")
                return@withContext false
            }

            val sourceHash = sha256(tempZip)
            val verifiedHash = sha256(verifyZip)

            if (!sourceHash.contentEquals(verifiedHash)) {
                report("PACK_HASH_MISMATCH")
                return@withContext false
            }

            if (tempZip.length() != verifyZip.length()) {
                report("PACK_LENGTH_MISMATCH")
                return@withContext false
            }

            // Same-directory rename: atomically replaces the old destination.
            // The original remains untouched if verification or rename fails.
            Os.rename(
                encryptedTemp.absolutePath,
                destContainer.absolutePath
            )

            report(
                "PACK_ATOMIC_RENAME_SUCCESS",
                "size=${destContainer.length()}"
            )
            true
        } catch (e: Exception) {
            android.util.Log.e("ContainerEngine", "Container pack failed", e)
            report(
                "PACK_EXCEPTION",
                "type=${e.javaClass.simpleName}"
            )
            false
        } finally {
            tempZip?.delete()
            encryptedTemp?.delete()
            verifyZip?.delete()
        }
    }

    suspend fun unpackContainer(
        sourceContainer: File,
        destFolder: File,
        password: String
    ): Boolean = withContext(Dispatchers.IO) {
        var tempZip: File? = null
        var stagingDir: File? = null

        try {
            if (!sourceContainer.isFile || destFolder.exists()) {
                return@withContext false
            }

            val parent = destFolder.parentFile
                ?: return@withContext false

            if (!parent.exists() && !parent.mkdirs()) {
                return@withContext false
            }

            if (!parent.isDirectory || destFolder.exists()) {
                return@withContext false
            }

            val prefix = ByteArray(4)
            FileInputStream(sourceContainer).use { input ->
                if (!readFully(input, prefix)) {
                    return@withContext false
                }
            }

            val magic = String(prefix, Charsets.US_ASCII)

            tempZip = File.createTempFile(
                "svct-unpack-",
                ".zip",
                parent
            )

            val decryptSuccess = when (magic) {
                "SVC3" -> {
                    val passwordChars = password.toCharArray()
                    try {
                        FileInputStream(sourceContainer).use { input ->
                            FileOutputStream(tempZip).use { output ->
                                CryptoStreamV3.decrypt(
                                    CryptoStreamV3.Format.CONTAINER,
                                    passwordChars,
                                    input,
                                    output
                                )
                            }
                        }
                    } finally {
                        passwordChars.fill('\u0000')
                    }
                }

                "SVC2", "SVC1" -> {
                    val header = ByteArray(HEADER_SIZE)

                    FileInputStream(sourceContainer).use { input ->
                        if (!readFully(input, header)) {
                            return@withContext false
                        }
                    }

                    val expectedMagic =
                        if (magic == "SVC2") MAGIC_V2 else MAGIC_V1

                    if (!header.copyOfRange(0, 4).contentEquals(expectedMagic)) {
                        return@withContext false
                    }

                    val salt = header.copyOfRange(4, HEADER_SIZE)
                    val passwordChars = password.toCharArray()

                    try {
                        val key = CryptoManager.deriveKey(passwordChars, salt)

                        FileInputStream(sourceContainer).use { input ->
                            var remaining = HEADER_SIZE.toLong()

                            while (remaining > 0L) {
                                val skipped = input.skip(remaining)
                                if (skipped > 0L) {
                                    remaining -= skipped
                                } else {
                                    if (input.read() < 0) {
                                        return@use false
                                    }
                                    remaining--
                                }
                            }

                            FileOutputStream(tempZip).use { output ->
                                if (magic == "SVC2") {
                                    CryptoManager.decryptStream(key, input, output)
                                } else {
                                    CryptoManager.decryptLegacyStream(key, input, output)
                                }
                            }
                        }
                    } finally {
                        passwordChars.fill('\u0000')
                        salt.fill(0)
                        header.fill(0)
                    }
                }

                else -> false
            }

            if (!decryptSuccess) {
                return@withContext false
            }

            // Staging dibuat sebagai sibling agar publikasi akhir dapat
            // menggunakan rename pada filesystem yang sama.
            val staging = File(
                parent,
                ".${destFolder.name}.unpack-${java.util.UUID.randomUUID()}"
            )

            if (!staging.mkdir()) {
                return@withContext false
            }
            stagingDir = staging

            ZipArchiveIntegrity.extract(tempZip, staging)

            // Jangan pernah menimpa direktori tujuan yang muncul selama
            // proses ekstraksi.
            if (destFolder.exists()) {
                return@withContext false
            }

            android.system.Os.rename(
                staging.absolutePath,
                destFolder.absolutePath
            )

            stagingDir = null
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        } finally {
            tempZip?.delete()
            stagingDir?.deleteRecursively()
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0

        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) return false
            if (count == 0) continue
            offset += count
        }

        return true
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")

        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)

            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }

        return digest.digest()
    }

    private fun zipFolder(folder: File, zipFile: File) {
        val noFollow = LinkOption.NOFOLLOW_LINKS
        if (Files.isSymbolicLink(folder.toPath()) ||
            !Files.isDirectory(folder.toPath(), noFollow)
        ) {
            throw IOException("Container source must be a real directory")
        }

        val root = folder.canonicalFile
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            val buffer = ByteArray(64 * 1024)

            fun addDirectory(directory: File) {
                val path = directory.toPath()
                if (Files.isSymbolicLink(path) ||
                    !Files.isDirectory(path, noFollow)
                ) {
                    throw IOException("Unsupported directory entry")
                }

                val children = directory.listFiles()?.sortedBy { it.name }
                    ?: throw IOException("Unable to list Container directory")

                for (child in children) {
                    val childPath = child.toPath()
                    if (Files.isSymbolicLink(childPath)) {
                        throw IOException("Symbolic links are not supported in Containers")
                    }

                    when {
                        Files.isDirectory(childPath, noFollow) -> {
                            val name = child.relativeTo(root).path
                                .replace(File.separatorChar, '/') + "/"
                            val entry = ZipEntry(name)
                            entry.time = child.lastModified()
                            zos.putNextEntry(entry)
                            zos.closeEntry()
                            addDirectory(child)
                        }

                        Files.isRegularFile(childPath, noFollow) -> {
                            val name = child.relativeTo(root).path
                                .replace(File.separatorChar, '/')
                            val entry = ZipEntry(name)
                            entry.time = child.lastModified()
                            zos.putNextEntry(entry)

                            val input: InputStream = try {
                                FileInputStream(child)
                            } catch (openError: Exception) {
                                val rootOps = FileAccessManager.rootOperations
                                if (!rootOps.isAvailable()) throw openError
                                openRootInputStream(child) ?: throw openError
                            }

                            input.use { stream ->
                                while (true) {
                                    val count = stream.read(buffer)
                                    if (count < 0) break
                                    if (count > 0) zos.write(buffer, 0, count)
                                }
                            }
                            zos.closeEntry()
                        }

                        else -> throw IOException("Unsupported filesystem entry in Container")
                    }
                }
            }

            addDirectory(root)
        }
    }

    /**
     * Root stream uses an argument-array process and a single-quoted path.
     * Closing validates the su exit code, rejecting truncated reads.
     */
    private fun openRootInputStream(file: File): InputStream? {
        fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"

        val command = "cat -- ${shellQuote(file.absolutePath)} 2>/dev/null"
        val process = try {
            Runtime.getRuntime().exec(arrayOf("su", "-c", command))
        } catch (_: Exception) {
            return null
        }

        try {
            process.outputStream.close()
            process.errorStream.close()
        } catch (_: Exception) {
            process.destroyForcibly()
            return null
        }

        return object : FilterInputStream(process.inputStream) {
            private var closed = false

            override fun close() {
                if (closed) return
                closed = true

                var streamError: IOException? = null
                try {
                    super.close()
                } catch (e: IOException) {
                    streamError = e
                }

                try {
                    if (!process.waitFor(2, TimeUnit.MINUTES)) {
                        process.destroyForcibly()
                        throw IOException("Privileged file read timed out")
                    }
                    if (process.exitValue() != 0) {
                        throw IOException("Privileged file read failed")
                    }
                } catch (e: InterruptedException) {
                    process.destroyForcibly()
                    Thread.currentThread().interrupt()
                    throw IOException("Privileged file read interrupted", e)
                } finally {
                    try { process.errorStream.close() } catch (_: Exception) {}
                }

                streamError?.let { throw it }
            }
        }
    }


}

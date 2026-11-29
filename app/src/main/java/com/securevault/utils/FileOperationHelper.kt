package com.securevault.utils

import com.securevault.fs.FileAccessManager
import com.securevault.fs.FileAccessProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

enum class ConflictAction { REPLACE, SKIP, KEEP_BOTH }

sealed class FileResult {
    object Success : FileResult()
    object Conflict : FileResult()
    object Failure : FileResult()
}

object FileOperationHelper {

    private val provider: FileAccessProvider
        get() = FileAccessManager.getProvider()

    suspend fun copy(
        source: File,
        destinationDir: File,
        conflictAction: ConflictAction? = null
    ): FileResult = withContext(Dispatchers.IO) {
        transfer(source, destinationDir, conflictAction, false)
    }

    suspend fun move(
        source: File,
        destinationDir: File,
        conflictAction: ConflictAction? = null
    ): FileResult = withContext(Dispatchers.IO) {
        transfer(source, destinationDir, conflictAction, true)
    }

    private fun transfer(
        source: File,
        destinationDir: File,
        conflictAction: ConflictAction?,
        removeSource: Boolean
    ): FileResult {
        try {
            if (!exists(source)) return FileResult.Failure
            if (!exists(destinationDir) || !isDirectory(destinationDir)) {
                return FileResult.Failure
            }

            val sourcePath = source.canonicalPath
            var destination = File(destinationDir, source.name)

            if (isDirectory(source) &&
                destination.canonicalPath.startsWith(sourcePath + File.separator)
            ) {
                return FileResult.Failure
            }

            if (exists(destination)) {
                when (conflictAction) {
                    null -> return FileResult.Conflict
                    ConflictAction.SKIP -> return FileResult.Success
                    ConflictAction.REPLACE -> {
                        // Source and destination are the same file: nothing to replace.
                        if (sourcePath == destination.canonicalPath) {
                            return FileResult.Success
                        }
                    }
                    ConflictAction.KEEP_BOTH -> {
                        val extension = source.name.substringAfterLast(".", "")
                        val baseName = if (extension.isEmpty()) {
                            source.name
                        } else {
                            source.name.substringBeforeLast(".")
                        }

                        var index = 1
                        do {
                            val candidate = if (extension.isEmpty()) {
                                "$baseName ($index)"
                            } else {
                                "$baseName ($index).$extension"
                            }
                            destination = File(destinationDir, candidate)
                            index++
                        } while (exists(destination))
                    }
                }
            }

            val staging = File(
                destinationDir,
                ".${destination.name}.svlt-${UUID.randomUUID()}.tmp"
            )
            val backup = File(
                destinationDir,
                ".${destination.name}.svlt-${UUID.randomUUID()}.bak"
            )

            if (exists(staging) || exists(backup)) return FileResult.Failure

            var copied = copyTree(source, staging)
            var standardVerification = copied && verifyTree(source, staging)
            var rootCopy = false

            if (!standardVerification) {
                if (exists(staging) && !deletePath(staging)) {
                    return FileResult.Failure
                }

                copied = try {
                    FileAccessManager.rootOperations.isAvailable() &&
                        FileAccessManager.rootOperations.copyAsRoot(
                            source.absolutePath,
                            staging.absolutePath
                        )
                } catch (_: Exception) {
                    false
                }

                if (!copied) {
                    if (exists(staging)) deletePath(staging)
                    return FileResult.Failure
                }

                rootCopy = true
            }

            // Root fallback wajib diverifikasi sebelum staging dipromosikan.
            // Jika source tidak dapat diverifikasi oleh proses aplikasi,
            // operasi harus gagal secara aman.
            if (rootCopy) {
                val stagingVerified = try {
                    FileAccessManager.rootOperations.verifyCopyAsRoot(
                        source.absolutePath,
                        staging.absolutePath
                    )
                } catch (_: Exception) {
                    false
                }

                if (!stagingVerified) {
                    deletePath(staging)
                    return FileResult.Failure
                }
            }

            var backedUp = false

            if (exists(destination)) {
                if (!movePath(destination, backup)) {
                    deletePath(staging)
                    return FileResult.Failure
                }
                backedUp = true
            }

            if (!movePath(staging, destination)) {
                if (backedUp) movePath(backup, destination)
                deletePath(staging)
                return FileResult.Failure
            }

            // Semua jalur copy, termasuk root fallback, wajib diverifikasi
            // kembali setelah staging dipindahkan ke destination.
            val destinationVerified = if (rootCopy) {
                try {
                    FileAccessManager.rootOperations.verifyCopyAsRoot(
                        source.absolutePath,
                        destination.absolutePath
                    )
                } catch (_: Exception) {
                    false
                }
            } else {
                verifyTree(source, destination)
            }

            if (!destinationVerified) {
                deletePath(destination)
                if (backedUp) movePath(backup, destination)
                return FileResult.Failure
            }

            if (removeSource) {
                if (!deletePath(source)) {
                    // Jangan menghapus hasil salinan: sumber mungkin sudah
                    // terhapus sebagian dan hasil salinan menjadi recovery.
                    return FileResult.Failure
                }
            }

            if (backedUp) deletePath(backup)

            return FileResult.Success
        } catch (_: Exception) {
            return FileResult.Failure
        }
    }

    private fun copyTree(source: File, destination: File): Boolean {
        return try {
            val sourcePath = source.toPath()
            val destinationPath = destination.toPath()
            val noFollow = LinkOption.NOFOLLOW_LINKS

            if (Files.isSymbolicLink(sourcePath) ||
                Files.isSymbolicLink(destinationPath)
            ) return false

            val sourceDirectory = Files.isDirectory(sourcePath, noFollow)
            val sourceRegularFile = Files.isRegularFile(sourcePath, noFollow)
            if (!sourceDirectory && !sourceRegularFile) return false
            if (sourceRegularFile && !source.canRead()) return false

            if (sourceDirectory) {
                if (destination.exists()) {
                    if (!Files.isDirectory(destinationPath, noFollow)) return false
                } else if (!destination.mkdirs() &&
                    !Files.isDirectory(destinationPath, noFollow)
                ) {
                    return false
                }

                val children = source.listFiles() ?: return false
                for (child in children) {
                    if (!copyTree(child, File(destination, child.name))) return false
                }
                destination.setLastModified(source.lastModified())
                true
            } else {
                source.copyTo(destination, overwrite = false)
                destination.setLastModified(source.lastModified())
                Files.isRegularFile(destinationPath, noFollow) &&
                    destination.length() == source.length() &&
                    FileIntegrity.sameContent(source, destination)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun verifyTree(source: File, destination: File): Boolean {
        return try {
            val sourcePath = source.toPath()
            val destinationPath = destination.toPath()
            val noFollow = LinkOption.NOFOLLOW_LINKS

            if (Files.isSymbolicLink(sourcePath) ||
                Files.isSymbolicLink(destinationPath) ||
                !Files.exists(sourcePath, noFollow) ||
                !Files.exists(destinationPath, noFollow)
            ) return false

            val sourceDirectory = Files.isDirectory(sourcePath, noFollow)
            val destinationDirectory = Files.isDirectory(destinationPath, noFollow)
            if (sourceDirectory != destinationDirectory) return false

            if (sourceDirectory) {
                val sourceChildren = source.listFiles() ?: return false
                val destinationChildren = destination.listFiles() ?: return false
                if (sourceChildren.size != destinationChildren.size) return false

                sourceChildren.all { child ->
                    verifyTree(child, File(destination, child.name))
                }
            } else {
                if (!Files.isRegularFile(sourcePath, noFollow) ||
                    !Files.isRegularFile(destinationPath, noFollow)
                ) return false

                source.length() == destination.length() &&
                    FileIntegrity.sameContent(source, destination)
            }
        } catch (_: Exception) {
            false
        }
    }


    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private fun rootExists(file: File): Boolean {
        return try {
            val path = shellQuote(file.absolutePath)
            FileAccessManager.rootOperations.isAvailable() &&
                FileAccessManager.rootOperations.execAsRoot(
                    "test -e $path || test -L $path"
                )
        } catch (_: Exception) {
            false
        }
    }

    private fun exists(file: File): Boolean {
        val standardExists = try {
            provider.exists(file.absolutePath) ||
                Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            false
        }

        return standardExists || rootExists(file)
    }

    private fun isDirectory(file: File): Boolean {
        val standardDirectory = try {
            file.isDirectory
        } catch (_: Exception) {
            false
        }

        if (standardDirectory) return true

        return try {
            val path = shellQuote(file.absolutePath)
            FileAccessManager.rootOperations.isAvailable() &&
                FileAccessManager.rootOperations.execAsRoot(
                    "test -d $path"
                )
        } catch (_: Exception) {
            false
        }
    }

    private fun movePath(source: File, destination: File): Boolean {
        return try {
            if (provider.rename(source.absolutePath, destination.absolutePath)) {
                return exists(destination) && !exists(source)
            }

            if (FileAccessManager.rootOperations.isAvailable() &&
                FileAccessManager.rootOperations.moveAsRoot(
                    source.absolutePath,
                    destination.absolutePath
                )
            ) {
                return true
            }

            false
        } catch (_: Exception) {
            false
        }
    }

    private fun deletePath(file: File): Boolean {
        return try {
            if (!exists(file)) return true

            if (provider.deleteRecursively(file.absolutePath) && !exists(file)) {
                return true
            }

            if (FileAccessManager.rootOperations.isAvailable() &&
                FileAccessManager.rootOperations.deleteAsRoot(file.absolutePath)
            ) {
                return true
            }

            !exists(file)
        } catch (_: Exception) {
            false
        }
    }

    suspend fun delete(file: File): Boolean = withContext(Dispatchers.IO) {
        deletePath(file)
    }

    suspend fun rename(file: File, newName: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                if (!exists(file) || file.parentFile == null) return@withContext false
                if (newName.isBlank() || newName == "." || newName == "..") {
                    return@withContext false
                }
                if (newName.contains("/") || newName.contains("\\")) {
                    return@withContext false
                }

                val destination = File(file.parentFile, newName)
                if (file.canonicalPath == destination.canonicalPath) {
                    return@withContext true
                }
                if (exists(destination)) return@withContext false

                movePath(file, destination) &&
                    exists(destination) &&
                    !exists(file)
            } catch (_: Exception) {
                false
            }
        }
}

package com.securevault.fs

/**
 * Interface operasi yang butuh root.
 *
 * Impl:
 * - free flavor : FreeRootOperations -> stub, semua return false/null
 * - pro flavor  : ProRootOperations  -> real (libsu / su), fase 6.6D-3c
 */
interface RootOperations {
    fun isAvailable(): Boolean
    fun copyAsRoot(sourcePath: String, destPath: String): Boolean

    /**
     * Copy privileged source into an existing app-owned destination.
     * Destination ownership and permissions must remain app-readable.
     */
    fun copyToAppReadableFile(sourcePath: String, destPath: String): Boolean
    /** Verifikasi isi dan struktur sumber/tujuan menggunakan akses privileged. */
    fun verifyCopyAsRoot(sourcePath: String, destPath: String): Boolean
    fun deleteAsRoot(path: String): Boolean
    fun moveAsRoot(fromPath: String, toPath: String): Boolean
    fun execAsRoot(command: String): Boolean
    /** Return null kalau tidak bisa list via root (no root / gagal). */
    fun listWithRoot(path: String): List<FileInfo>?
}

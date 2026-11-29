package com.securevault.fs

import com.topjohnwu.superuser.Shell
import java.io.File
import java.util.concurrent.TimeUnit

class ProRootOperations : RootOperations {

    init {
        Shell.enableVerboseLogging = false
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setFlags(Shell.FLAG_MOUNT_MASTER)
                .setTimeout(10)
        )
    }

    override fun isAvailable(): Boolean {
        var process: Process? = null
        return try {
            process = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            process.outputStream.close()
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0
            }
        } catch (e: InterruptedException) {
            process?.destroyForcibly()
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            process?.destroyForcibly()
            false
        }
    }

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    override fun copyAsRoot(sourcePath: String, destPath: String): Boolean {
        return try {
            val parentDir = File(destPath).parent ?: return false
            val command =
                "mkdir -p -- ${quote(parentDir)} && " +
                "cp -a -- ${quote(sourcePath)} ${quote(destPath)} && " +
                "(test -e ${quote(destPath)} || test -L ${quote(destPath)})"
            execAsRoot(command)
        } catch (_: Exception) {
            false
        }
    }

    override fun copyToAppReadableFile(
        sourcePath: String,
        destPath: String
    ): Boolean {
        return try {
            // Destination is created by the app first.
            // Root writes into that existing inode, preserving app ownership.
            val command =
                "cat ${quote(sourcePath)} > ${quote(destPath)} && " +
                "test -f ${quote(destPath)}"
            execAsRoot(command)
        } catch (_: Exception) {
            false
        }
    }

    override fun verifyCopyAsRoot(sourcePath: String, destPath: String): Boolean {
        return try {
            val script = """
                verify_tree() (
                    src=§1
                    dst=§2

                    [ -e "§src" ] || [ -L "§src" ] || return 1
                    [ -e "§dst" ] || [ -L "§dst" ] || return 1

                    if [ -L "§src" ]; then
                        [ -L "§dst" ] || return 1
                        [ "$(readlink "§src")" = "$(readlink "§dst")" ] || return 1
                    elif [ -d "§src" ]; then
                        [ -d "§dst" ] && [ ! -L "§dst" ] || return 1

                        for source_child in "§src"/* "§src"/.[!.]* "§src"/..?*; do
                            [ -e "§source_child" ] || [ -L "§source_child" ] || continue
                            child_name=§{source_child##*/}
                            verify_tree "§source_child" "§dst/§child_name" || return 1
                        done

                        for destination_child in "§dst"/* "§dst"/.[!.]* "§dst"/..?*; do
                            [ -e "§destination_child" ] || [ -L "§destination_child" ] || continue
                            child_name=§{destination_child##*/}
                            [ -e "§src/§child_name" ] || [ -L "§src/§child_name" ] || return 1
                        done
                    elif [ -f "§src" ]; then
                        [ -f "§dst" ] && [ ! -L "§dst" ] || return 1

                        source_size=$( /system/bin/stat -c '%s' "§src" ) || return 1
                        destination_size=$( /system/bin/stat -c '%s' "§dst" ) || return 1
                        [ "§source_size" = "§destination_size" ] || return 1

                        source_digest=$(sha256sum "§src") || return 1
                        destination_digest=$(sha256sum "§dst") || return 1
                        source_digest=§{source_digest%% *}
                        destination_digest=§{destination_digest%% *}
                        [ -n "§source_digest" ] || return 1
                        [ "§source_digest" = "§destination_digest" ] || return 1
                    else
                        return 1
                    fi

                    return 0
                )

                verify_tree ${quote(sourcePath)} ${quote(destPath)}
            """.trimIndent().replace('§', '$')

            execAsRoot(script)
        } catch (_: Exception) {
            false
        }
    }

    override fun deleteAsRoot(path: String): Boolean {
        return execAsRoot(
            "rm -rf -- ${quote(path)} && " +
                "test ! -e ${quote(path)} && test ! -L ${quote(path)}"
        )
    }

    override fun moveAsRoot(fromPath: String, toPath: String): Boolean {
        return try {
            val parentDir = File(toPath).parent ?: return false
            val command =
                "mkdir -p -- ${quote(parentDir)} && " +
                "mv -- ${quote(fromPath)} ${quote(toPath)} && " +
                "(test -e ${quote(toPath)} || test -L ${quote(toPath)}) && " +
                "test ! -e ${quote(fromPath)} && test ! -L ${quote(fromPath)}"
            execAsRoot(command)
        } catch (_: Exception) {
            false
        }
    }

    override fun execAsRoot(command: String): Boolean {
        var process: Process? = null
        return try {
            // Keep process output from filling Runtime.exec pipes.
            val wrapped = "($command) >/dev/null 2>&1"
            process = Runtime.getRuntime().exec(arrayOf("su", "-c", wrapped))
            process.outputStream.close()

            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0
            }
        } catch (e: InterruptedException) {
            process?.destroyForcibly()
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            process?.destroyForcibly()
            false
        }
    }

    override fun listWithRoot(path: String): List<FileInfo>? {
        return try {
            val q = quote(path)

            // -L follows directory symlinks for metadata classification.
            // maxdepth=1 prevents recursive traversal and symlink loops.
            // NUL separators preserve filenames containing pipes/newlines.
            // Base64 transports the complete result safely through libsu.
            val cmd = """
                /system/bin/find -L $q -mindepth 1 -maxdepth 1 \
                    -printf '%p\0%s\0%M\0' |
                    /system/bin/base64
            """.trimIndent()

            val result = Shell.cmd(cmd).exec()
            if (!result.isSuccess) return null

            val encoded = result.out.joinToString("") { it.trim() }
            if (encoded.isEmpty()) return emptyList()

            val raw = android.util.Base64.decode(
                encoded,
                android.util.Base64.DEFAULT
            )

            val content = String(raw, Charsets.UTF_8)
            val fields = content.trimEnd('\u0000').split('\u0000')

            if (fields.size % 3 != 0) return null

            val output = ArrayList<FileInfo>(fields.size / 3)

            var index = 0
            while (index < fields.size) {
                val fullPath = fields[index]
                val size = fields[index + 1].toLongOrNull() ?: return null
                val mode = fields[index + 2]

                if (fullPath.isEmpty() || mode.isEmpty()) return null

                // With find -L, a symlink targeting a directory has
                // directory mode and remains navigable.
                val isDirectory = mode.startsWith("d")

                output.add(
                    FileInfo(
                        name = File(fullPath).name,
                        path = fullPath,
                        isDirectory = isDirectory,
                        size = size,
                        lastModified = 0L
                    )
                )

                index += 3
            }

            output
        } catch (_: Exception) {
            null
        }
    }

}

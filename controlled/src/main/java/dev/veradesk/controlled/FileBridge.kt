package dev.veradesk.controlled

import dev.veradesk.core.Frames
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64

/**
 * Root-assisted file browsing, restricted to user data locations. Network
 * callers cannot request arbitrary paths outside [allowedRoots] and cannot
 * write or delete anything.
 */
class FileBridge(private val rootManager: RootManager) {

    private val allowedRoots = listOf(
        "/sdcard",
        "/storage/emulated",
        "/data/media",
        "/data/local/tmp",
        "/storage/self/primary",
        "/mnt/sdcard"
    )

    fun list(requested: String): JSONObject {
        val canonical = canonicalize(requested)
        if (!isAllowed(canonical)) {
            throw IllegalArgumentException("Path is outside the allowed browsing roots")
        }
        val directory = File(canonical)
        if (!RootManager.authorized && (!directory.exists() || !directory.isDirectory)) {
            throw IllegalArgumentException("Not a directory: $canonical")
        }

        val entries = ArrayList<JSONObject>()
        val command = "find ${Shell.quote(canonical)} -maxdepth 1 -exec stat -c '%n|%s|%F|%Y' {} +"
        val rootResult = if (RootManager.authorized) {
            rootManager.exec(command, 15_000, 2 * 1024 * 1024)
        } else {
            RootManager.ExecResult(-1, "", false)
        }
        if (rootResult.exitCode == 0 && rootResult.output.isNotBlank()) {
            rootResult.output.lineSequence().forEach { line ->
                val parts = line.split("|", limit = 4)
                if (parts.size == 4) {
                    val fullPath = parts[0]
                    if (fullPath != canonical && fullPath != ".") {
                        val name = File(fullPath).name
                        if (name.isNotEmpty()) {
                            entries.add(
                                JSONObject()
                                    .put("name", name)
                                    .put("path", fullPath)
                                    .put("size", parts[1].toLongOrNull() ?: 0L)
                                    .put("type", parts[2])
                                    .put("time", parts[3].toLongOrNull() ?: 0L)
                            )
                        }
                    }
                }
            }
        }
        if (entries.isEmpty()) {
            directory.listFiles()?.forEach { file ->
                entries.add(
                    JSONObject()
                        .put("name", file.name)
                        .put("path", file.absolutePath)
                        .put("size", if (file.isDirectory) 0L else file.length())
                        .put("type", if (file.isDirectory) "directory" else "regular file")
                        .put("time", file.lastModified() / 1000L)
                )
            }
        }
        entries.sortWith(compareByDescending<JSONObject> { it.optString("type").contains("directory") }
            .thenBy { it.optString("name").lowercase() })
        return JSONObject()
            .put("path", canonical)
            .put("entries", JSONArray(entries))
    }

    fun read(requested: String): JSONObject {
        val canonical = canonicalize(requested)
        if (!isAllowed(canonical)) {
            throw IllegalArgumentException("Path is outside the allowed browsing roots")
        }
        val file = File(canonical)
        if (!RootManager.authorized && (!file.exists() || file.isDirectory)) {
            throw IllegalArgumentException("Not a readable file: $canonical")
        }

        val size = if (RootManager.authorized) {
            val stat = rootManager.exec("stat -c '%s|%F' ${Shell.quote(canonical)}", 5000).output.trim()
            val fields = stat.split("|", limit = 2)
            if (fields.size == 2 && fields[1].contains("directory", ignoreCase = true)) {
                throw IllegalArgumentException("Not a readable file: $canonical")
            }
            fields.firstOrNull()?.toLongOrNull() ?: file.length()
        } else {
            file.length()
        }
        if (size > Frames.MAX_FILE_BYTES) {
            throw IllegalArgumentException("File is larger than the ${Frames.MAX_FILE_BYTES / (1024 * 1024)} MB transfer limit")
        }

        val encoded = if (RootManager.authorized) {
            val maxOutput = ((Frames.MAX_FILE_BYTES * 4L / 3L) + 2L * 1024L * 1024L).toInt()
            val result = rootManager.exec("base64 ${Shell.quote(canonical)}", 60_000, maxOutput)
            if (result.exitCode != 0 || result.timedOut) {
                throw IllegalStateException(result.output.take(200).ifBlank { "Unable to read file" })
            }
            val encoded = result.output.filterNot { it.isWhitespace() }
            val maxEncoded = (Frames.MAX_FILE_BYTES * 4L / 3L) + 4096L
            if (encoded.length > maxEncoded) {
                throw IllegalArgumentException("File is larger than the transfer limit")
            }
            encoded
        } else {
            Base64.getEncoder().encodeToString(file.readBytes())
        }

        return JSONObject()
            .put("name", file.name)
            .put("path", canonical)
            .put("size", size)
            .put("base64", encoded)
    }

    private fun canonicalize(path: String): String {
        val trimmed = path.trim()
        require(trimmed.isNotEmpty()) { "Path is required" }
        require(!trimmed.contains('\n') && !trimmed.contains('\u0000')) { "Invalid path" }
        return File(trimmed).canonicalPath
    }

    private fun isAllowed(canonical: String): Boolean =
        allowedRoots.any { canonical == it || canonical.startsWith("$it/") }
}

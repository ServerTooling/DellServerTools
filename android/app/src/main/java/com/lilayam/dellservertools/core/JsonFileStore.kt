package com.lilayam.dellservertools.core

import java.io.File

/**
 * A small text file written whole and atomically (temp file, then rename), so a crash or a kill mid-write leaves the
 * old content, never half of the new. Shared by the apps' on-device lists (reminders, runner alert memory).
 */
class JsonFileStore(private val file: File) {
    @Synchronized
    fun read(): String? = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    } catch (_: java.io.IOException) {
        null
    }

    @Synchronized
    fun write(text: String) {
        file.absoluteFile.parentFile?.mkdirs()
        val tmp = File(file.absolutePath + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            // Windows can't rename over an existing file with File.renameTo.
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

package com.lilayam.dellservertools.core

import java.io.File

/** Where a small text document lives: a file in the apps, memory in tests. */
interface TextStore {
    fun read(): String?
    fun write(text: String)
}

class MemoryTextStore(@Volatile var text: String? = null) : TextStore {
    override fun read() = text
    override fun write(text: String) {
        this.text = text
    }
}

/**
 * A small text file written whole and atomically (temp file, then rename), so a crash or a kill mid-write leaves the
 * old content, never half of the new. Shared by the apps' on-device lists (reminders, runner alert memory).
 */
class JsonFileStore(private val file: File) : TextStore {
    @Synchronized
    override fun read(): String? = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    } catch (_: java.io.IOException) {
        null
    }

    @Synchronized
    override fun write(text: String) {
        file.absoluteFile.parentFile?.mkdirs()
        val tmp = File(file.absolutePath + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            // Windows can't rename over an existing file with File.renameTo.
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

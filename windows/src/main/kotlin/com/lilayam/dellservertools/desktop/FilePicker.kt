package com.lilayam.dellservertools.desktop

import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/** Android's OpenDocument picker on the desktop: the native open-file dialog. Tests set [override]. */
object FilePicker {
    @Volatile
    var override: ((title: String) -> File?)? = null

    fun pick(title: String): File? {
        override?.let { return it(title) }
        val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
        dialog.isVisible = true
        val name = dialog.file ?: return null
        return File(dialog.directory.orEmpty(), name)
    }
}

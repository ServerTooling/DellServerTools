package com.lilayam.dellservertools.desktop

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.lilayam.dellservertools.desktop.storage.AppDirs

fun main() = application {
    val services = Services.open(AppDirs.default())
    Window(onCloseRequest = ::exitApplication, title = "Dell Server Tools") {
        App(services)
    }
}

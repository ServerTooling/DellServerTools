package com.lilayam.dellservertools.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.window.Window
import com.lilayam.dellservertools.desktop.update.UpdateController
import androidx.compose.ui.window.application
import com.lilayam.dellservertools.desktop.storage.AppDirs

fun main() = application {
    val services = Services.open(AppDirs.default())
    Window(onCloseRequest = ::exitApplication, title = "Dell Server Tools") {
        val scope = rememberControllerScope()
        App(services, remember { UpdateController(scope) }, onExit = ::exitApplication)
    }
}

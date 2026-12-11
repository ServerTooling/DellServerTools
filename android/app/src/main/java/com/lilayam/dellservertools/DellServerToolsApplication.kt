package com.lilayam.dellservertools

import android.app.Application
import com.lilayam.dellservertools.logs.LogShipWorker

/** Sets up the app's own log (errors, crashes, background jobs) before anything can fail. */
class DellServerToolsApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LogShipWorker.install(this)
    }
}

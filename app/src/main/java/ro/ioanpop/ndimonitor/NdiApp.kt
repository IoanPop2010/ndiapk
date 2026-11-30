package ro.ioanpop.ndimonitor

import android.app.Application

class NdiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NdiHub.init(this)
    }
}

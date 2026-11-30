package ro.ioanpop.ndimonitor

import android.app.Application
import android.os.Build
import org.json.JSONObject
import java.io.File

class NdiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        writeNdiConfig()
        NdiHub.init(this)
    }

    /**
     * Without a config NDI on Android names the machine "LOCALHOST", so receivers
     * (Studio Monitor, vMix) try to reach "localhost" = themselves. Give it a real name.
     */
    private fun writeNdiConfig() {
        try {
            val dir = File(filesDir, ".ndi").apply { mkdirs() }
            val machine = machineName(this)
            val json = JSONObject().put("ndi", JSONObject().put("machinename", machine))
            File(dir, "ndi-config.v1.json").writeText(json.toString(2))
            NdiNative.homeDir = filesDir.absolutePath
            NdiNative.configDir = dir.absolutePath
        } catch (_: Throwable) {}
    }

    companion object {
        fun machineName(app: Application): String {
            val saved = app.getSharedPreferences("ndi_camera", MODE_PRIVATE).getString("machine", null)
            if (!saved.isNullOrBlank()) return saved
            val m = (Build.MODEL ?: "ANDROID").uppercase()
                .replace(Regex("[^A-Z0-9-]+"), "-").trim('-').take(20)
            return m.ifEmpty { "ANDROID" }
        }
    }
}

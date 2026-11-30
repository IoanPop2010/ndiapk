package ro.ioanpop.ndimonitor

import android.view.Surface
import java.nio.ByteBuffer

/** JNI bridge to libndi.so (see src/main/cpp/ndibridge.cpp). */
object NdiNative {
    const val FRAME_NONE = 0
    const val FRAME_VIDEO = 1
    const val FRAME_AUDIO = 2
    const val FRAME_METADATA = 3
    const val FRAME_ERROR = 4
    const val FRAME_STATUS_CHANGE = 100

    private var loadError: String? = null
    private var loaded = false

    /** Set by NdiApp: app files dir (HOME) and the folder holding ndi-config.v1.json. */
    @Volatile var homeDir: String? = null
    @Volatile var configDir: String? = null

    /** Loads libndi and initializes NDI. Returns null on success, otherwise an error text. */
    @Synchronized
    fun ensureLoaded(): String? {
        if (loaded) return null
        loadError?.let { return it }
        return try {
            System.loadLibrary("ndibridge")
            val err = load(homeDir, configDir)
            if (err == null) loaded = true else loadError = err
            err
        } catch (t: Throwable) {
            loadError = "Bibliotecă nativă: ${t.message}"
            loadError
        }
    }

    @JvmStatic private external fun load(home: String?, configDir: String?): String?
    @JvmStatic external fun version(): String
    @JvmStatic external fun findCreate(extraIps: String?): Long
    @JvmStatic external fun findDestroy(handle: Long)
    @JvmStatic external fun findSources(handle: Long, timeoutMs: Int): Array<String>
    @JvmStatic external fun recvCreate(name: String?, url: String?, lowBandwidth: Boolean): Long
    @JvmStatic external fun recvSetSurface(handle: Long, surface: Surface?)
    @JvmStatic external fun recvDestroy(handle: Long)
    @JvmStatic external fun recvCapture(handle: Long, timeoutMs: Int, info: IntArray,
                                        audio: FloatArray?, wantAudio: Boolean): Int

    // ---- sender ----
    @JvmStatic external fun sendCreate(name: String): Long
    @JvmStatic external fun sendDestroy(handle: Long)
    @JvmStatic external fun sendSourceName(handle: Long): String
    @JvmStatic external fun sendSourceUrl(handle: Long): String
    @JvmStatic external fun sendConnections(handle: Long): Int
    /** bit0 = program (live), bit1 = preview */
    @JvmStatic external fun sendTally(handle: Long): Int
    @JvmStatic external fun sendVideoYuv(handle: Long,
                                         y: ByteBuffer, yRowStride: Int, yPixelStride: Int,
                                         u: ByteBuffer, v: ByteBuffer, uvRowStride: Int, uvPixelStride: Int,
                                         width: Int, height: Int, rotate180: Boolean, frN: Int, frD: Int)
    @JvmStatic external fun sendAudio(handle: Long, data: FloatArray, samples: Int, channels: Int, rate: Int)
}

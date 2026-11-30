package ro.ioanpop.ndimonitor

import android.content.Context
import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import me.walkerknapp.devolay.Devolay
import me.walkerknapp.devolay.DevolayFinder
import me.walkerknapp.devolay.DevolayReceiver
import me.walkerknapp.devolay.DevolaySource
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Owns the single NDI finder for the whole app.
 * - Auto-discovery (mDNS) runs permanently.
 * - Manual IPs are passed to NDI as "extra IPs": NDI queries those machines directly
 *   (useful across VLANs / subnets or when mDNS is blocked by the router).
 */
object NdiHub {
    private const val TAG = "NdiHub"
    private const val PREFS = "ndi_monitor"
    private const val KEY_IPS = "manual_ips"

    private lateinit var appContext: Context
    @Suppress("unused")
    private var nsdManager: NsdManager? = null   // NDI on Android needs a live NsdManager instance
    private var multicastLock: WifiManager.MulticastLock? = null

    private val lock = Any()
    private var finder: DevolayFinder? = null
    private var currentSources: Array<DevolaySource> = emptyArray()
    @Volatile private var finderDirty = true
    @Volatile private var running = false

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(List<String>) -> Unit>()

    @Volatile var sourceNames: List<String> = emptyList(); private set
    @Volatile var ndiVersion: String = ""; private set
    @Volatile var initError: String? = null; private set

    val manualIps: MutableList<String> = mutableListOf()

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
        nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("ndi-monitor").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) { Log.w(TAG, "multicast lock", e) }

        val saved = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_IPS, "") ?: ""
        manualIps.clear()
        manualIps.addAll(saved.split(",").map { it.trim() }.filter { it.isNotEmpty() })

        start()
    }

    private fun start() {
        if (running) return
        running = true
        Thread({ loop() }, "ndi-finder").apply { isDaemon = true; start() }
    }

    private fun loop() {
        try {
            Devolay.loadLibraries()
            ndiVersion = try { Devolay.getNDIVersion() ?: "" } catch (_: Throwable) { "" }
        } catch (t: Throwable) {
            initError = "NDI nu a putut fi încărcat: ${t.message}"
            Log.e(TAG, "load", t)
            notifyListeners()
            return
        }
        while (running) {
            try {
                if (finderDirty) {
                    synchronized(lock) {
                        finder?.close()
                        currentSources = emptyArray()
                        val extra = synchronized(manualIps) { manualIps.joinToString(",") }
                        finder = DevolayFinder(true, null, extra.ifEmpty { null })
                        finderDirty = false
                    }
                }
                val f = finder ?: continue
                f.waitForSources(1000)
                synchronized(lock) {
                    if (!finderDirty && finder === f) {
                        currentSources = f.getCurrentSources()
                        sourceNames = currentSources.map { it.sourceName }.sorted()
                    }
                }
                notifyListeners()
            } catch (t: Throwable) {
                Log.e(TAG, "finder loop", t)
                Thread.sleep(1000)
            }
        }
    }

    private fun notifyListeners() {
        val snapshot = sourceNames
        main.post { listeners.forEach { it(snapshot) } }
    }

    fun addListener(l: (List<String>) -> Unit) { listeners.add(l); l(sourceNames) }
    fun removeListener(l: (List<String>) -> Unit) { listeners.remove(l) }

    fun addIp(ip: String): Boolean {
        synchronized(manualIps) {
            if (manualIps.contains(ip)) return false
            manualIps.add(ip)
        }
        persist(); finderDirty = true
        return true
    }

    fun removeIp(ip: String) {
        synchronized(manualIps) { manualIps.remove(ip) }
        persist(); finderDirty = true
    }

    fun refresh() { finderDirty = true }

    private fun persist() {
        val v = synchronized(manualIps) { manualIps.joinToString(",") }
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_IPS, v).apply()
    }

    /** Connects [receiver] to the source named [name] while the source handle is guaranteed valid. */
    fun connect(receiver: DevolayReceiver, name: String): Boolean = synchronized(lock) {
        val src = currentSources.firstOrNull {
            try { it.sourceName == name } catch (_: Throwable) { false }
        } ?: return false
        receiver.connect(src)
        true
    }
}

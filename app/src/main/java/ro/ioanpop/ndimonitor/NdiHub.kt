package ro.ioanpop.ndimonitor

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Collects NDI sources from three independent paths:
 *  1. Android NsdManager (_ndi._tcp) – system mDNS, works on every Android version
 *  2. NDI SDK's own finder (+ manual IPs as "extra IPs")
 *  3. Manual IPs probed directly (unicast DNS-SD + TCP port scan)
 * Every source carries an "ip:port" URL so the receiver can connect directly.
 */
object NdiHub {
    private const val TAG = "NdiHub"
    private const val PREFS = "ndi_monitor"
    private const val KEY_IPS = "manual_ips"
    private const val SERVICE_TYPE = "_ndi._tcp."

    private lateinit var app: Context
    private var nsd: NsdManager? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val main = Handler(Looper.getMainLooper())

    val manualIps: MutableList<String> = mutableListOf()

    private val nsdSources = ConcurrentHashMap<String, NdiSource>()
    @Volatile private var finderSources: List<NdiSource> = emptyList()
    private val manualResults = ConcurrentHashMap<String, ManualProbe.Result>()

    @Volatile var ndiError: String? = null; private set
    @Volatile var ndiVersion: String = ""; private set
    @Volatile var nsdState: String = "pornire…"; private set

    @Volatile private var finderDirty = true
    @Volatile private var probeNow = true

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun init(ctx: Context) {
        app = ctx.applicationContext
        // NDI on Android requires a live NsdManager instance; we also use it for discovery.
        nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
        try {
            val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("ndi-monitor").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) { Log.w(TAG, "multicast lock", e) }

        val saved = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_IPS, "") ?: ""
        manualIps.addAll(saved.split(",").map { it.trim() }.filter { it.isNotEmpty() })

        startNsd()
        Thread({ finderLoop() }, "ndi-finder").apply { isDaemon = true; start() }
        Thread({ probeLoop() }, "ndi-probe").apply { isDaemon = true; start() }
    }

    // ---------------------------------------------------------------- listeners

    fun addListener(l: () -> Unit) { listeners.add(l); l() }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyChanged() { main.post { listeners.forEach { it() } } }

    /** Merged, de-duplicated list. */
    fun sources(): List<NdiSource> {
        val byName = LinkedHashMap<String, NdiSource>()
        fun put(s: NdiSource) {
            val prev = byName[s.name]
            if (prev == null || (prev.url.isEmpty() && s.url.isNotEmpty())) byName[s.name] = s
        }
        nsdSources.values.forEach(::put)
        finderSources.forEach(::put)
        manualResults.values.forEach { r ->
            r.named.forEach { (n, port) ->
                put(NdiSource(n, if (port > 0) "${r.ip}:$port" else "", "IP manual"))
            }
        }
        val usedUrls = byName.values.map { it.url }.toSet()
        val result = byName.values.sortedBy { it.name.lowercase() }.toMutableList()
        manualResults.values.forEach { r ->
            r.openPorts.filter { "${r.ip}:$it" !in usedUrls }.forEach { port ->
                result.add(NdiSource("${r.ip} (port $port)", "${r.ip}:$port", "port NDI deschis"))
            }
        }
        return result
    }

    /** True if Android's own mDNS browser currently sees a source with this exact NDI name. */
    fun nsdSees(name: String): Boolean = nsdSources.containsKey(name)

    fun manualStatus(): String = synchronized(manualIps) { manualIps.toList() }.joinToString("\n") { ip ->
        val r = manualResults[ip] ?: return@joinToString "$ip: se verifică…"
        val parts = mutableListOf<String>()
        parts += if (r.mdnsAnswered) "DNS-SD: ${r.named.size} surse" else "DNS-SD: fără răspuns"
        parts += if (r.openPorts.isEmpty()) "porturi 5961-5980 închise/blocate"
                 else "porturi deschise: ${r.openPorts.joinToString(",")}"
        "$ip → " + parts.joinToString(" · ")
    }

    fun phoneIp(): String {
        return try {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val lp = cm.getLinkProperties(cm.activeNetwork) ?: return "fără rețea"
            lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress ?: "fără IPv4"
        } catch (_: Throwable) { "?" }
    }

    // ---------------------------------------------------------------- manual IPs

    fun addIp(ip: String): Boolean {
        synchronized(manualIps) { if (ip in manualIps) return false; manualIps.add(ip) }
        persist(); finderDirty = true; probeNow = true; notifyChanged()
        return true
    }

    fun removeIp(ip: String) {
        synchronized(manualIps) { manualIps.remove(ip) }
        manualResults.remove(ip)
        persist(); finderDirty = true; notifyChanged()
    }

    fun refresh() {
        nsdSources.clear()
        restartNsd()
        finderDirty = true; probeNow = true
        notifyChanged()
    }

    private fun persist() {
        val v = synchronized(manualIps) { manualIps.joinToString(",") }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_IPS, v).apply()
    }

    // ---------------------------------------------------------------- Android NSD

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    private fun startNsd() {
        val mgr = nsd ?: return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { nsdState = "activ"; notifyChanged() }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                nsdState = "eroare $errorCode"; notifyChanged()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) { enqueueResolve(info) }
            override fun onServiceLost(info: NsdServiceInfo) {
                nsdSources.remove(unescape(info.serviceName)); notifyChanged()
            }
        }
        discoveryListener = l
        try { mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
        catch (t: Throwable) { nsdState = "eroare: ${t.message}"; Log.e(TAG, "nsd", t) }
    }

    private fun restartNsd() {
        val mgr = nsd ?: return
        discoveryListener?.let { try { mgr.stopServiceDiscovery(it) } catch (_: Throwable) {} }
        discoveryListener = null
        main.postDelayed({ startNsd() }, 300)
    }

    private fun enqueueResolve(info: NsdServiceInfo) {
        synchronized(resolveQueue) { resolveQueue.addLast(info) }
        pumpResolve()
    }

    @Suppress("DEPRECATION")
    private fun pumpResolve() {
        val mgr = nsd ?: return
        val next: NsdServiceInfo
        synchronized(resolveQueue) {
            if (resolving) return
            next = resolveQueue.removeFirstOrNull() ?: return
            resolving = true
        }
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                synchronized(resolveQueue) { resolving = false }
                if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                    main.postDelayed({ enqueueResolve(si) }, 500)
                } else {
                    // keep it visible by name even if resolution failed
                    val n = unescape(si.serviceName)
                    nsdSources.putIfAbsent(n, NdiSource(n, "", "mDNS"))
                    notifyChanged()
                }
                pumpResolve()
            }

            override fun onServiceResolved(si: NsdServiceInfo) {
                synchronized(resolveQueue) { resolving = false }
                val host = pickHost(si)
                val n = unescape(si.serviceName)
                nsdSources[n] = NdiSource(n, if (host != null && si.port > 0) "$host:${si.port}" else "", "mDNS")
                notifyChanged()
                pumpResolve()
            }
        }
        try { mgr.resolveService(next, listener) }
        catch (t: Throwable) { synchronized(resolveQueue) { resolving = false }; Log.e(TAG, "resolve", t) }
    }

    @Suppress("DEPRECATION")
    private fun pickHost(si: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= 34) {
            si.hostAddresses.firstOrNull { it is Inet4Address }?.let { return it.hostAddress }
        }
        val h = si.host ?: return null
        return if (h is Inet4Address) h.hostAddress else null
    }

    /** Some Android versions return DNS escapes like "PC\\032\\040Screen\\0411\\041". */
    private fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 4 <= s.length && s.substring(i + 1, i + 4).all(Char::isDigit)) {
                sb.append(s.substring(i + 1, i + 4).toInt().toChar()); i += 4
            } else if (c == '\\' && i + 1 < s.length) {
                sb.append(s[i + 1]); i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- NDI SDK finder

    private fun finderLoop() {
        val err = NdiNative.ensureLoaded()
        if (err != null) { ndiError = err; notifyChanged(); return }
        ndiVersion = try { NdiNative.version() } catch (_: Throwable) { "" }
        notifyChanged()
        var handle = 0L
        while (true) {
            try {
                if (finderDirty || handle == 0L) {
                    if (handle != 0L) NdiNative.findDestroy(handle)
                    val extra = synchronized(manualIps) { manualIps.joinToString(",") }
                    handle = NdiNative.findCreate(extra.ifEmpty { null })
                    finderDirty = false
                    if (handle == 0L) { Thread.sleep(2000); continue }
                }
                val arr = NdiNative.findSources(handle, 1000)
                val list = ArrayList<NdiSource>()
                var i = 0
                while (i + 1 < arr.size) { list.add(NdiSource(arr[i], arr[i + 1], "NDI")); i += 2 }
                if (list != finderSources) { finderSources = list; notifyChanged() }
            } catch (t: Throwable) {
                Log.e(TAG, "finder", t); Thread.sleep(1000)
            }
        }
    }

    // ---------------------------------------------------------------- manual probing

    private fun probeLoop() {
        var last = 0L
        while (true) {
            try {
                val now = System.currentTimeMillis()
                if (probeNow || now - last > 6000) {
                    probeNow = false; last = now
                    val ips = synchronized(manualIps) { manualIps.toList() }
                    for (ip in ips) {
                        val r = ManualProbe.probe(ip)
                        if (synchronized(manualIps) { ip in manualIps }) {
                            manualResults[ip] = r
                            notifyChanged()
                        }
                    }
                }
                Thread.sleep(300)
            } catch (t: Throwable) {
                Log.e(TAG, "probe", t); Thread.sleep(1000)
            }
        }
    }
}

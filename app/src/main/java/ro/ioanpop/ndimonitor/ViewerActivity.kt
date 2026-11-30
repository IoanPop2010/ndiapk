package ro.ioanpop.ndimonitor

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import kotlin.math.max

class ViewerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_NAME = "name"
        const val EXTRA_URL = "url"
        private const val PREFS = "ndi_monitor"
    }

    private lateinit var srcName: String
    private var srcUrl: String = ""
    private lateinit var surface: SurfaceView
    private lateinit var container: FrameLayout
    private lateinit var overlay: View
    private lateinit var infoText: TextView
    private lateinit var stateText: TextView
    private lateinit var audioBtn: MaterialButton
    private lateinit var qualityBtn: MaterialButton
    private lateinit var meter: VuMeterView

    private val recvLock = Any()
    private var recvHandle = 0L                 // guarded by recvLock
    private var currentSurface: android.view.Surface? = null  // guarded by recvLock

    @Volatile private var running = false
    @Volatile private var audioOn = true
    @Volatile private var lowBandwidth = false
    private var worker: Thread? = null

    private var videoW = 0
    private var videoH = 0
    private var videoAspect = 0f

    private var audioTrack: AudioTrack? = null
    private var atRate = 0
    private var atChannels = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_viewer)
        hideSystemBars()

        srcName = intent.getStringExtra(EXTRA_NAME) ?: run { finish(); return }
        srcUrl = intent.getStringExtra(EXTRA_URL) ?: ""
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        audioOn = prefs.getBoolean("audio", true)
        lowBandwidth = prefs.getBoolean("low_bw", false)

        surface = findViewById(R.id.surface)
        container = findViewById(R.id.videoContainer)
        overlay = findViewById(R.id.overlay)
        infoText = findViewById(R.id.infoText)
        stateText = findViewById(R.id.stateText)
        audioBtn = findViewById(R.id.audioBtn)
        qualityBtn = findViewById(R.id.qualityBtn)
        meter = findViewById(R.id.vuMeter)
        findViewById<TextView>(R.id.titleText).text =
            if (srcUrl.isNotEmpty()) "$srcName  ·  $srcUrl" else srcName

        surface.holder.addCallback(this)
        container.setOnClickListener {
            overlay.visibility = if (overlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitSurface() }
        findViewById<View>(R.id.backBtn).setOnClickListener { finish() }

        audioBtn.setOnClickListener {
            audioOn = !audioOn
            prefs.edit().putBoolean("audio", audioOn).apply()
            updateButtons()
        }
        qualityBtn.setOnClickListener {
            lowBandwidth = !lowBandwidth
            prefs.edit().putBoolean("low_bw", lowBandwidth).apply()
            updateButtons()
            stopWorker(); startWorker()
        }
        updateButtons()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun updateButtons() {
        audioBtn.text = if (audioOn) "Audio: ON" else "Audio: OFF"
        qualityBtn.text = if (lowBandwidth) "Calitate: Proxy" else "Calitate: Full"
    }

    /** Aspect-fit the SurfaceView inside its container. */
    private fun fitSurface() {
        if (videoW <= 0 || videoH <= 0) return
        val cw = container.width; val ch = container.height
        if (cw <= 0 || ch <= 0) return
        val aspect = if (videoAspect > 0f) videoAspect else videoW.toFloat() / videoH
        var w = cw; var h = (cw / aspect).toInt()
        if (h > ch) { h = ch; w = (ch * aspect).toInt() }
        val lp = surface.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w; lp.height = h
            surface.layoutParams = lp
        }
    }

    override fun onResume() { super.onResume(); hideSystemBars(); startWorker() }
    override fun onPause() { stopWorker(); super.onPause() }

    override fun surfaceCreated(h: SurfaceHolder) {
        synchronized(recvLock) {
            currentSurface = h.surface
            if (recvHandle != 0L) NdiNative.recvSetSurface(recvHandle, h.surface)
        }
    }
    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(h: SurfaceHolder) {
        synchronized(recvLock) {
            currentSurface = null
            if (recvHandle != 0L) NdiNative.recvSetSurface(recvHandle, null)
        }
    }

    private fun startWorker() {
        if (running) return
        running = true
        worker = Thread({ receiveLoop() }, "ndi-recv").apply { start() }
    }

    private fun stopWorker() {
        running = false
        worker?.join(3000)
        worker = null
    }

    private fun setState(text: String?) = runOnUiThread {
        stateText.text = text ?: ""
        stateText.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun receiveLoop() {
        val err = NdiNative.ensureLoaded()
        if (err != null) { setState("NDI nu s-a încărcat:\n$err"); running = false; return }

        setState("Se conectează la\n$srcName" + if (srcUrl.isNotEmpty()) "\n($srcUrl)" else "")
        val h = NdiNative.recvCreate(srcName, srcUrl.ifEmpty { null }, lowBandwidth)
        if (h == 0L) { setState("Nu s-a putut crea receiverul NDI"); running = false; return }
        synchronized(recvLock) {
            recvHandle = h
            currentSurface?.let { NdiNative.recvSetSurface(h, it) }
        }

        val info = IntArray(12)
        val audioBuf = FloatArray(2 * 16384)
        val start = SystemClock.elapsedRealtime()
        var lastVideo = 0L
        var stateShown = true
        var frames = 0
        var fpsStart = SystemClock.elapsedRealtime()
        var fps = 0f
        var lastInfo = ""
        var lastMeter = 0L
        var peakL = 0f; var peakR = 0f

        try {
            while (running) {
                when (NdiNative.recvCapture(h, 100, info, audioBuf, audioOn)) {
                    NdiNative.FRAME_VIDEO -> {
                        val now = SystemClock.elapsedRealtime()
                        lastVideo = now
                        if (stateShown) { setState(null); stateShown = false }
                        val w = info[0]; val hh = info[1]
                        val aspect = java.lang.Float.intBitsToFloat(info[5])
                        if (w != videoW || hh != videoH || aspect != videoAspect) {
                            videoW = w; videoH = hh; videoAspect = aspect
                            runOnUiThread { fitSurface() }
                        }
                        frames++
                        if (now - fpsStart >= 1000) {
                            fps = frames * 1000f / (now - fpsStart); frames = 0; fpsStart = now
                        }
                        val nominal = if (info[4] != 0) info[3].toFloat() / info[4] else 0f
                        val s = "%d×%d @ %.2f fps · %s · primit %.1f fps".format(w, hh, nominal, fourcc(info[2]), fps)
                        if (s != lastInfo) { lastInfo = s; runOnUiThread { infoText.text = s } }
                    }
                    NdiNative.FRAME_AUDIO -> {
                        peakL = max(peakL, info[9] / 1e6f); peakR = max(peakR, info[10] / 1e6f)
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastMeter > 50) {
                            val l = peakL; val r = peakR
                            meter.post { meter.setLevels(l, r) }
                            peakL = 0f; peakR = 0f; lastMeter = now
                        }
                        playAudio(info[6], info[7], info[8], audioBuf)
                    }
                    NdiNative.FRAME_ERROR -> {
                        setState("Conexiune pierdută – reîncerc…"); stateShown = true
                        Thread.sleep(300)
                    }
                    else -> {}
                }
                val now = SystemClock.elapsedRealtime()
                if (!stateShown) {
                    if (now - lastVideo > 2500) { setState("Fără semnal video"); stateShown = true }
                } else if (lastVideo == 0L && now - start > 6000) {
                    setState("Nu vine semnal de la\n$srcName" +
                        (if (srcUrl.isNotEmpty()) "\n($srcUrl)" else "") +
                        "\n\nVerifică firewall-ul pe calculatorul sursă\n(porturile TCP 5959-5990 trebuie permise)")
                    stateShown = true
                }
            }
        } catch (t: Throwable) {
            setState("Eroare: ${t.message}")
        } finally {
            synchronized(recvLock) {
                recvHandle = 0L
                NdiNative.recvDestroy(h)
            }
            audioTrack?.let { try { it.stop() } catch (_: Throwable) {}; it.release() }
            audioTrack = null; atRate = 0; atChannels = 0
            meter.post { meter.setLevels(0f, 0f) }
        }
    }

    private fun fourcc(v: Int): String {
        val b = ByteArray(4) { ((v shr (8 * it)) and 0xff).toByte() }
        return String(b, Charsets.US_ASCII).trim()
    }

    private fun playAudio(rate: Int, ch: Int, samples: Int, buf: FloatArray) {
        if (!audioOn) {
            audioTrack?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) { it.pause(); it.flush() } }
            return
        }
        if (rate <= 0 || ch <= 0 || samples <= 0 || samples * ch > buf.size) return
        if (audioTrack == null || atRate != rate || atChannels != ch) {
            audioTrack?.release()
            val mask = if (ch == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_FLOAT)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(rate).setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                .setBufferSizeInBytes(max(minBuf * 2, rate * ch * 4 / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            atRate = rate; atChannels = ch
        }
        val track = audioTrack ?: return
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
        track.write(buf, 0, samples * ch, AudioTrack.WRITE_NON_BLOCKING)
    }
}

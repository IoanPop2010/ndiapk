package ro.ioanpop.ndimonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import me.walkerknapp.devolay.DevolayAudioFrame
import me.walkerknapp.devolay.DevolayFrameFourCCType
import me.walkerknapp.devolay.DevolayFrameType
import me.walkerknapp.devolay.DevolayReceiver
import me.walkerknapp.devolay.DevolayVideoFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

class ViewerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_SOURCE = "source"
        private const val PREFS = "ndi_monitor"
    }

    private lateinit var sourceName: String
    private lateinit var surface: SurfaceView
    private lateinit var overlay: View
    private lateinit var infoText: TextView
    private lateinit var stateText: TextView
    private lateinit var audioBtn: MaterialButton
    private lateinit var qualityBtn: MaterialButton
    private lateinit var meter: VuMeterView

    @Volatile private var holder: SurfaceHolder? = null
    @Volatile private var running = false
    @Volatile private var audioOn = true
    @Volatile private var lowBandwidth = false
    private var worker: Thread? = null

    // Rendering state (worker thread only)
    private var bitmap: Bitmap? = null
    private var rowBuf: ByteBuffer? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val swapRB = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
        0f, 0f, 1f, 0f, 0f,
        0f, 1f, 0f, 0f, 0f,
        1f, 0f, 0f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )))
    private val dst = Rect()

    private var audioTrack: AudioTrack? = null
    private var atRate = 0
    private var atChannels = 0
    private var floatBuf = FloatArray(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_viewer)
        hideSystemBars()

        sourceName = intent.getStringExtra(EXTRA_SOURCE) ?: run { finish(); return }
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        audioOn = prefs.getBoolean("audio", true)
        lowBandwidth = prefs.getBoolean("low_bw", false)

        surface = findViewById(R.id.surface)
        overlay = findViewById(R.id.overlay)
        infoText = findViewById(R.id.infoText)
        stateText = findViewById(R.id.stateText)
        audioBtn = findViewById(R.id.audioBtn)
        qualityBtn = findViewById(R.id.qualityBtn)
        meter = findViewById(R.id.vuMeter)
        findViewById<TextView>(R.id.titleText).text = sourceName

        surface.holder.addCallback(this)
        surface.setOnClickListener {
            overlay.visibility = if (overlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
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
            restartWorker()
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

    override fun onResume() { super.onResume(); hideSystemBars(); startWorker() }
    override fun onPause() { stopWorker(); super.onPause() }

    override fun surfaceCreated(h: SurfaceHolder) { holder = h }
    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) { holder = h }
    override fun surfaceDestroyed(h: SurfaceHolder) { holder = null }

    private fun restartWorker() { stopWorker(); startWorker() }

    private fun startWorker() {
        if (running) return
        running = true
        worker = Thread({ receiveLoop() }, "ndi-recv").apply { start() }
    }

    private fun stopWorker() {
        running = false
        worker?.join(2000)
        worker = null
    }

    private fun setState(text: String?) = runOnUiThread {
        stateText.text = text ?: ""
        stateText.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun setInfo(text: String) = runOnUiThread { infoText.text = text }

    private fun receiveLoop() {
        setState("Se conectează…")
        val bw = if (lowBandwidth) DevolayReceiver.RECEIVE_BANDWIDTH_LOWEST
                 else DevolayReceiver.RECEIVE_BANDWIDTH_HIGHEST
        val receiver = try {
            DevolayReceiver(DevolayReceiver.ColorFormat.RGBX_RGBA, bw, false, "NDI Monitor (Android)")
        } catch (t: Throwable) {
            setState("Eroare NDI: ${t.message}"); running = false; return
        }

        // The source may need a moment to show up in the finder (e.g. after an IP was just added)
        val deadline = SystemClock.elapsedRealtime() + 8000
        var connected = false
        while (running && !connected && SystemClock.elapsedRealtime() < deadline) {
            connected = NdiHub.connect(receiver, sourceName)
            if (!connected) Thread.sleep(250)
        }
        if (!connected) {
            if (running) setState("Sursa nu mai este disponibilă")
            receiver.close(); running = false; return
        }

        val video = DevolayVideoFrame()
        val audio = DevolayAudioFrame()
        var lastVideo = SystemClock.elapsedRealtime()
        var noSignalShown = false
        var frames = 0
        var fpsWindowStart = SystemClock.elapsedRealtime()
        var measuredFps = 0f
        var lastInfo = ""

        try {
            while (running) {
                when (receiver.receiveCapture(video, audio, null, 100)) {
                    DevolayFrameType.VIDEO -> {
                        drawVideo(video)
                        val now = SystemClock.elapsedRealtime()
                        lastVideo = now
                        if (noSignalShown || frames == 0 && measuredFps == 0f) { setState(null); noSignalShown = false }
                        frames++
                        if (now - fpsWindowStart >= 1000) {
                            measuredFps = frames * 1000f / (now - fpsWindowStart)
                            frames = 0; fpsWindowStart = now
                        }
                        val nominal = if (video.frameRateD != 0)
                            video.frameRateN.toFloat() / video.frameRateD else 0f
                        val fourcc = video.fourCCType?.name ?: "?"
                        val info = "${video.xResolution}×${video.yResolution} @ %.2f fps · %s · primit %.1f fps"
                            .format(nominal, fourcc, measuredFps)
                        if (info != lastInfo) { lastInfo = info; setInfo(info) }
                    }
                    DevolayFrameType.AUDIO -> handleAudio(audio)
                    DevolayFrameType.ERROR -> {
                        setState("Conexiune pierdută – reconectare…")
                        Thread.sleep(500)
                        NdiHub.connect(receiver, sourceName)
                    }
                    else -> {}
                }
                if (!noSignalShown && SystemClock.elapsedRealtime() - lastVideo > 2500) {
                    setState("Fără semnal video")
                    noSignalShown = true
                }
            }
        } catch (t: Throwable) {
            setState("Eroare: ${t.message}")
        } finally {
            video.close()
            audio.close()
            receiver.close()
            audioTrack?.let { try { it.stop() } catch (_: Throwable) {}; it.release() }
            audioTrack = null; atRate = 0; atChannels = 0
            meter.post { meter.setLevels(0f, 0f) }
        }
    }

    private fun drawVideo(frame: DevolayVideoFrame) {
        val w = frame.xResolution
        val h = frame.yResolution
        if (w <= 0 || h <= 0) return
        val type = frame.fourCCType
        if (type != DevolayFrameFourCCType.RGBA && type != DevolayFrameFourCCType.RGBX &&
            type != DevolayFrameFourCCType.BGRA && type != DevolayFrameFourCCType.BGRX) return

        val data = frame.data ?: return
        val stride = frame.lineStride.takeIf { it > 0 } ?: (w * 4)

        val old = bitmap
        val bmp: Bitmap = if (old == null || old.width != w || old.height != h) {
            old?.recycle()
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                it.setHasAlpha(false)
                bitmap = it
            }
        } else old

        data.rewind()
        if (stride == w * 4) {
            data.limit(minOf(data.capacity(), w * 4 * h))
            bmp.copyPixelsFromBuffer(data)
        } else {
            val need = w * 4 * h
            var rb = rowBuf
            if (rb == null || rb.capacity() < need) {
                rb = ByteBuffer.allocateDirect(need); rowBuf = rb
            }
            rb.clear()
            val row = ByteArray(w * 4)
            for (y in 0 until h) {
                data.position(y * stride)
                data.get(row)
                rb.put(row)
            }
            rb.flip()
            bmp.copyPixelsFromBuffer(rb)
        }

        paint.colorFilter = if (type == DevolayFrameFourCCType.BGRA || type == DevolayFrameFourCCType.BGRX) swapRB else null

        val hld = holder ?: return
        val canvas: Canvas = try {
            (if (Build.VERSION.SDK_INT >= 26) hld.lockHardwareCanvas() else hld.lockCanvas()) ?: return
        } catch (_: Throwable) { return }
        try {
            val cw = canvas.width; val ch = canvas.height
            var aspect = frame.aspectRatio
            if (aspect <= 0f) aspect = w.toFloat() / h
            var dw = cw; var dh = (cw / aspect).toInt()
            if (dh > ch) { dh = ch; dw = (ch * aspect).toInt() }
            val left = (cw - dw) / 2; val top = (ch - dh) / 2
            dst.set(left, top, left + dw, top + dh)
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(bmp, null, dst, paint)
        } finally {
            try { hld.unlockCanvasAndPost(canvas) } catch (_: Throwable) {}
        }
    }

    private fun handleAudio(frame: DevolayAudioFrame) {
        val samples = frame.samples
        val ch = frame.channels
        val rate = frame.sampleRate
        if (samples <= 0 || ch <= 0 || rate <= 0) return
        val data = frame.data?.duplicate()?.order(ByteOrder.LITTLE_ENDIAN) ?: return
        val strideBytes = if (frame.channelStride > 0) frame.channelStride else samples * 4
        val outCh = if (ch >= 2) 2 else 1

        // VU meter (peak per channel, first two channels)
        var pl = 0f; var pr = 0f
        for (i in 0 until samples step 4) {
            pl = max(pl, abs(data.getFloat(i * 4)))
            if (ch >= 2) pr = max(pr, abs(data.getFloat(strideBytes + i * 4)))
        }
        if (ch < 2) pr = pl
        meter.post { meter.setLevels(pl, pr) }

        if (!audioOn) {
            audioTrack?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) { it.pause(); it.flush() } }
            return
        }

        if (audioTrack == null || atRate != rate || atChannels != outCh) {
            audioTrack?.release()
            val mask = if (outCh == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_FLOAT)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(rate).setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                .setBufferSizeInBytes(max(minBuf * 2, rate * outCh * 4 / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            atRate = rate; atChannels = outCh
        }
        val track = audioTrack ?: return
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()

        val n = samples * outCh
        if (floatBuf.size < n) floatBuf = FloatArray(n)
        for (i in 0 until samples) {
            floatBuf[i * outCh] = data.getFloat(i * 4)
            if (outCh == 2) floatBuf[i * 2 + 1] = data.getFloat(strideBytes + i * 4)
        }
        // Non-blocking: if the buffer is full we drop audio instead of stalling video
        track.write(floatBuf, 0, n, AudioTrack.WRITE_NON_BLOCKING)
    }
}

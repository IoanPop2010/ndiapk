package ro.ioanpop.ndimonitor

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.max

/** Phone camera + microphone → NDI source on the network. */
class CameraActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "ndi_camera"
        private const val REQ_PERMS = 42
    }

    private lateinit var preview: PreviewView
    private lateinit var tally: View
    private lateinit var statusText: TextView
    private lateinit var stateText: TextView
    private lateinit var startBtn: MaterialButton
    private lateinit var lensBtn: MaterialButton
    private lateinit var resBtn: MaterialButton
    private lateinit var fpsBtn: MaterialButton
    private lateinit var micBtn: MaterialButton
    private lateinit var nameBtn: MaterialButton

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private var sourceName = ""
    private var res1080 = true
    private var fps = 30
    private var micOn = true
    private var frontLens = false

    private val sendLock = ReentrantReadWriteLock()
    @Volatile private var sender = 0L
    @Volatile private var fullName = ""
    @Volatile private var advertInfo = ""
    @Volatile private var streaming = false
    @Volatile private var frN = 30
    @Volatile private var frD = 1

    private lateinit var analysisExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile private var audioRunning = false
    private var audioThread: Thread? = null

    @Volatile private var sentFrames = 0
    @Volatile private var frameW = 0
    @Volatile private var frameH = 0
    private var lastFpsCheck = SystemClock.elapsedRealtime()
    private var measuredFps = 0f

    private val ui = Handler(Looper.getMainLooper())
    private var nsdRegistration: NsdManager.RegistrationListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_camera)
        hideSystemBars()

        preview = findViewById(R.id.cameraPreview)
        tally = findViewById(R.id.tallyBorder)
        statusText = findViewById(R.id.camStatus)
        stateText = findViewById(R.id.camState)
        startBtn = findViewById(R.id.startBtn)
        lensBtn = findViewById(R.id.lensBtn)
        resBtn = findViewById(R.id.resBtn)
        fpsBtn = findViewById(R.id.fpsBtn)
        micBtn = findViewById(R.id.micBtn)
        nameBtn = findViewById(R.id.nameBtn)
        preview.scaleType = PreviewView.ScaleType.FIT_CENTER

        sourceName = prefs.getString("name", null)?.takeIf { it != oldDefaultName() } ?: "Camera"
        res1080 = prefs.getBoolean("res1080", true)
        fps = prefs.getInt("fps", 30)
        micOn = prefs.getBoolean("mic", true)
        frontLens = prefs.getBoolean("front", false)

        analysisExecutor = Executors.newSingleThreadExecutor()

        startBtn.setOnClickListener { if (streaming) stopStreaming() else startStreaming() }
        lensBtn.setOnClickListener {
            frontLens = !frontLens; save(); bindCamera()
        }
        resBtn.setOnClickListener {
            res1080 = !res1080; save(); bindCamera()
        }
        fpsBtn.setOnClickListener {
            fps = when (fps) { 25 -> 30; 30 -> 50; 50 -> 60; else -> 25 }
            save(); bindCamera()
        }
        micBtn.setOnClickListener {
            micOn = !micOn; save()
            if (micOn) ensurePermissions() else stopAudio()
            if (micOn && streaming && hasPerm(Manifest.permission.RECORD_AUDIO)) startAudio()
            updateButtons()
        }
        nameBtn.setOnClickListener { editName() }
        updateButtons()

        if (ensurePermissions()) onPermissionsReady()
    }

    // default used by v1.0.3 (machine name was LOCALHOST then, so the model was put in the source name)
    private fun oldDefaultName(): String =
        (Build.MODEL ?: "Android").replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "Android" } + " Camera"

    private fun save() {
        prefs.edit().putString("name", sourceName).putBoolean("res1080", res1080).putInt("fps", fps)
            .putBoolean("mic", micOn).putBoolean("front", frontLens).apply()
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
        startBtn.text = if (streaming) "■ STOP" else "● START"
        startBtn.setBackgroundColor(if (streaming) Color.rgb(90, 90, 90) else Color.rgb(229, 72, 77))
        lensBtn.text = if (frontLens) "Cameră: față" else "Cameră: spate"
        resBtn.text = if (res1080) "1080p" else "720p"
        fpsBtn.text = "$fps fps"
        micBtn.text = if (micOn) "Mic: ON" else "Mic: OFF"
        nameBtn.text = "Nume: $sourceName"
    }

    private fun setState(text: String?) = runOnUiThread {
        stateText.text = text ?: ""
        stateText.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------ permissions

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissions(): Boolean {
        val need = mutableListOf<String>()
        if (!hasPerm(Manifest.permission.CAMERA)) need += Manifest.permission.CAMERA
        if (micOn && !hasPerm(Manifest.permission.RECORD_AUDIO)) need += Manifest.permission.RECORD_AUDIO
        if (need.isEmpty()) return true
        ActivityCompat.requestPermissions(this, need.toTypedArray(), REQ_PERMS)
        return false
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) { micOn = false; save() }
        if (cameraProvider == null) onPermissionsReady()
        else if (micOn && streaming) startAudio()
    }

    private fun onPermissionsReady() {
        if (!hasPerm(Manifest.permission.CAMERA)) {
            setState("Aplicația are nevoie de acces la cameră.\nPermite-l din Setări → Aplicații → NDI Monitor.")
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
            startStreaming()
        }, ContextCompat.getMainExecutor(this))
    }

    // ------------------------------------------------------------ camera

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val selector = if (frontLens) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val info = try { selector.filter(provider.availableCameraInfos).firstOrNull() } catch (_: Throwable) { null }
        if (info == null) {
            setState("Camera ${if (frontLens) "frontală" else "principală"} nu e disponibilă"); return
        }

        // pick an AE fps range the camera supports
        val ranges: Array<Range<Int>> = try {
            Camera2CameraInfo.from(info)
                .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?: emptyArray()
        } catch (_: Throwable) { emptyArray() }
        val range = ranges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: ranges.filter { it.upper == fps }.maxByOrNull { it.lower }
            ?: ranges.filter { it.upper >= fps }.minByOrNull { it.upper }
            ?: ranges.maxByOrNull { it.upper }
        val effectiveFps = range?.upper ?: fps
        if (effectiveFps != fps) setStateBriefly("Camera nu suportă $fps fps – folosesc $effectiveFps fps")
        frN = effectiveFps; frD = 1

        val target = if (res1080) Size(1920, 1080) else Size(1280, 720)
        val resSel = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(target,
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()

        val previewBuilder = Preview.Builder().setResolutionSelector(resSel)
        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(resSel)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setTargetRotation(preview.display?.rotation ?: android.view.Surface.ROTATION_90)
        if (range != null) {
            Camera2Interop.Extender(previewBuilder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            Camera2Interop.Extender(analysisBuilder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        }
        val previewUc = previewBuilder.build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        val analysis = analysisBuilder.build()
        analysis.setAnalyzer(analysisExecutor) { image ->
            try {
                if (streaming && sender != 0L) {
                    val p = image.planes
                    sendLock.read {
                        val h = sender
                        if (h != 0L) {
                            NdiNative.sendVideoYuv(h,
                                p[0].buffer, p[0].rowStride, p[0].pixelStride,
                                p[1].buffer, p[2].buffer, p[1].rowStride, p[1].pixelStride,
                                image.width, image.height,
                                image.imageInfo.rotationDegrees == 180, frN, frD)
                            frameW = image.width; frameH = image.height
                            sentFrames++
                        }
                    }
                }
            } catch (t: Throwable) {
                setState("Eroare video: ${t.message}")
            } finally {
                image.close()
            }
        }

        try {
            provider.unbindAll()
            provider.bindToLifecycle(this, selector, previewUc, analysis)
        } catch (t: Throwable) {
            setState("Camera nu a pornit: ${t.message}")
        }
    }

    private fun setStateBriefly(text: String) {
        setState(text)
        ui.postDelayed({ if (stateText.text == text) setState(null) }, 3000)
    }

    // ------------------------------------------------------------ NDI sender

    private fun startStreaming() {
        if (streaming) return
        Thread {
            val err = NdiNative.ensureLoaded()
            if (err != null) { setState("NDI nu s-a încărcat:\n$err"); return@Thread }
            val h = NdiNative.sendCreate(sourceName)
            if (h == 0L) { setState("Nu s-a putut crea sursa NDI"); return@Thread }
            sendLock.write { sender = h }
            fullName = NdiNative.sendSourceName(h)
            streaming = true
            runOnUiThread {
                updateButtons()
                if (micOn && hasPerm(Manifest.permission.RECORD_AUDIO)) startAudio()
                ui.removeCallbacks(statusTick); ui.post(statusTick)
            }
            setState(null)
            ensureAdvertised(h)
        }.start()
    }

    private fun stopStreaming() {
        streaming = false
        stopAudio()
        unregisterNsd()
        sendLock.write {
            if (sender != 0L) NdiNative.sendDestroy(sender)
            sender = 0L
        }
        fullName = ""
        advertInfo = ""
        tally.visibility = View.INVISIBLE
        updateButtons()
        statusText.text = "Oprit · apasă START ca să apară în vMix / Studio Monitor"
    }

    private val statusTick = object : Runnable {
        override fun run() {
            if (!streaming) return
            var conns = 0; var t = 0
            sendLock.read {
                val h = sender
                if (h != 0L) { conns = NdiNative.sendConnections(h); t = NdiNative.sendTally(h) }
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastFpsCheck >= 1000) {
                measuredFps = sentFrames * 1000f / (now - lastFpsCheck)
                sentFrames = 0; lastFpsCheck = now
            }
            val tallyColor = when {
                t and 1 != 0 -> Color.rgb(229, 40, 40)
                t and 2 != 0 -> Color.rgb(40, 200, 80)
                else -> 0
            }
            if (tallyColor != 0) {
                (tally.background as? GradientDrawable)?.setStroke(dp(10), tallyColor)
                tally.visibility = View.VISIBLE
            } else tally.visibility = View.INVISIBLE

            val tallyTxt = when { t and 1 != 0 -> " · PROGRAM"; t and 2 != 0 -> " · PREVIEW"; else -> "" }
            statusText.text = "● NDI: ${fullName.ifEmpty { sourceName }}$tallyTxt\n" +
                "$conns ${if (conns == 1) "conexiune" else "conexiuni"} · " +
                "${frameW}×${frameH} · ${String.format(java.util.Locale.US, "%.1f", measuredFps)} fps · IP ${NdiHub.phoneIp()}" +
                (if (advertInfo.isNotEmpty()) "\n$advertInfo" else "")
            ui.postDelayed(this, 500)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /**
     * NDI advertises itself via mDNS. On some Android versions that path is broken,
     * so if the source is not visible through Android's own mDNS after a few seconds,
     * we register it ourselves with NsdManager (same name, same port).
     */
    private fun ensureAdvertised(h: Long) {
        advertInfo = "anunț: se verifică…"
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!streaming || sender != h) return
            if (fullName.isNotEmpty() && NdiHub.nsdSees(fullName)) { advertInfo = "anunț: NDI (mDNS)"; return }
            Thread.sleep(250)
        }
        if (!streaming || sender != h || fullName.isEmpty()) return

        // Port of the NDI sender: from the SDK if it tells us, otherwise probe locally.
        val url = sendLock.read { if (sender == h) NdiNative.sendSourceUrl(h) else "" }
        val port = url.substringAfterLast(':', "").toIntOrNull()
            ?: (5961..5999).firstOrNull { p ->
                try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", p), 150); true } } catch (_: Throwable) { false }
            }
        if (port == null) { advertInfo = "anunț: indisponibil (adaugă IP-ul manual în vMix)"; return }
        if (!streaming || sender != h) return

        val nsd = getSystemService(NSD_SERVICE) as NsdManager
        val info = NsdServiceInfo().apply {
            serviceName = fullName
            serviceType = "_ndi._tcp"
            this.port = port
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(si: NsdServiceInfo) { advertInfo = "anunț: Android, port $port" }
            override fun onRegistrationFailed(si: NsdServiceInfo, errorCode: Int) {
                advertInfo = "anunț: eroare $errorCode (adaugă IP-ul manual în vMix)"
            }
            override fun onServiceUnregistered(si: NsdServiceInfo) {}
            override fun onUnregistrationFailed(si: NsdServiceInfo, errorCode: Int) {}
        }
        runOnUiThread {
            if (!streaming || sender != h) return@runOnUiThread
            try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l); nsdRegistration = l }
            catch (t: Throwable) { advertInfo = "anunț: eroare ${t.message}" }
        }
    }

    private fun unregisterNsd() {
        val l = nsdRegistration ?: return
        nsdRegistration = null
        try { (getSystemService(NSD_SERVICE) as NsdManager).unregisterService(l) } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------ audio

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        if (audioRunning || !hasPerm(Manifest.permission.RECORD_AUDIO)) return
        audioRunning = true
        audioThread = Thread({
            val rate = 48000
            var channels = 2
            var rec: AudioRecord? = null
            for (mask in intArrayOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)) {
                try {
                    val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_FLOAT)
                    if (min <= 0) continue
                    val r = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate, mask,
                        AudioFormat.ENCODING_PCM_FLOAT, max(min * 2, rate * 4))
                    if (r.state == AudioRecord.STATE_INITIALIZED) {
                        rec = r; channels = if (mask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1; break
                    }
                    r.release()
                } catch (_: Throwable) {}
            }
            val recorder = rec
            if (recorder == null) { setStateBriefly("Microfonul nu a putut porni"); audioRunning = false; return@Thread }
            val samples = rate / 50   // 20 ms
            val buf = FloatArray(samples * channels)
            try {
                recorder.startRecording()
                while (audioRunning) {
                    val n = recorder.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) continue
                    sendLock.read {
                        val h = sender
                        if (h != 0L) NdiNative.sendAudio(h, buf, n / channels, channels, rate)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { recorder.stop() } catch (_: Throwable) {}
                recorder.release()
            }
        }, "ndi-mic").apply { start() }
    }

    private fun stopAudio() {
        audioRunning = false
        audioThread?.join(500)
        audioThread = null
    }

    // ------------------------------------------------------------ name

    private fun editName() {
        val input = EditText(this).apply {
            setText(sourceName); setSelection(sourceName.length); setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle("Numele sursei NDI")
            .setView(input)
            .setPositiveButton("Salvează") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty() && n != sourceName) {
                    sourceName = n; save()
                    if (streaming) { stopStreaming(); startStreaming() }
                }
            }
            .setNegativeButton("Anulează", null)
            .show()
    }

    // ------------------------------------------------------------ lifecycle

    override fun onResume() { super.onResume(); hideSystemBars() }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        if (streaming || sender != 0L) stopStreaming()
        cameraProvider?.unbindAll()
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}

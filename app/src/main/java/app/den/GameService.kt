package app.den

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.io.OutputStream
import kotlin.math.sqrt

/**
 * Keeps Game Mode alive with the screen off or while another app is open (foreground service + wake lock),
 * shows the floating Thai subtitle over other apps, and (optionally) captures the audio other apps play
 * so it can be translated without a microphone.
 */
class GameService : Service() {

    companion object {
        @Volatile var instance: GameService? = null
        // floating subtitle look: "top" | "center" | "bottom", text size (sp), accent colour
        @Volatile var oPos = "top"
        @Volatile var oSize = 20f
        @Volatile var oColor = Color.rgb(124, 255, 107)
        const val CH = "den_game"
        var onLevel: ((Float) -> Unit)? = null
        var onCaptureState: ((String) -> Unit)? = null

        fun canOverlay(ctx: Context) = Settings.canDrawOverlays(ctx)
    }

    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var overlay: LinearLayout? = null
    private var enText: TextView? = null
    private var thText: TextView? = null

    // ---- phone audio capture ----
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    @Volatile private var capturing = false
    @Volatile var sink: OutputStream? = null // the speech recognizer's current audio pipe
    val capturingNow get() = capturing
    private var micMode = false
    @Volatile var loudMs = 0L // loud audio since the recognizer last answered (stream-engine watchdog)

    // ---- speaker pitch (F0) per phrase, for male/female ----
    private val f0s = ArrayList<Double>()
    @Synchronized private fun addF0(v: Double) { f0s.add(v); if (f0s.size > 400) f0s.removeAt(0) }
    @Synchronized fun peekF0(): Double = median(f0s.takeLast(40))
    @Synchronized fun takeF0(): Double { val m = median(f0s); f0s.clear(); return m }
    private fun median(l: List<Double>): Double = if (l.size < 3) 0.0 else l.sorted()[l.size / 2]

    /** Autocorrelation pitch of one 16 kHz frame, 0 when it isn't clear voiced speech. */
    private fun pitch(x: ShortArray, n: Int): Double {
        if (n < 512) return 0.0
        var energy = 0.0
        for (i in 0 until 512) energy += x[i].toDouble() * x[i]
        if (energy / 512 < 250000.0) return 0.0 // too quiet
        var best = 0.0; var bestLag = 0
        for (lag in 40..228) { // 400 Hz .. 70 Hz
            var c = 0.0
            for (i in 0 until 512 - lag) c += x[i].toDouble() * x[i + lag]
            if (c > best) { best = c; bestLag = lag }
        }
        return if (bestLag > 0 && best / energy > 0.45) 16000.0 / bestLag else 0.0
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "เกมโหมด", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val wantCapture = intent?.getBooleanExtra("capture", false) == true
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("DEN เกมโหมดกำลังแปล")
            .setContentText(if (wantCapture) "ฟังเสียงจากแอปในเครื่อง → แปลไทย" else "ฟังจากไมค์ → แปลไทย")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (wantCapture) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        try {
            startForeground(7, n, type)
        } catch (e: Exception) {
            onCaptureState?.invoke("service_error")
            stopSelf(); return START_NOT_STICKY
        }
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "den:game").apply { acquire(4 * 60 * 60 * 1000L) }
        }
        if (wantCapture && !capturing) {
            val code = intent!!.getIntExtra("code", 0)
            @Suppress("DEPRECATION") val data: Intent? = intent.getParcelableExtra("data")
            if (data != null) startCapture(code, data) else onCaptureState?.invoke("capture_denied")
        }
        if (!wantCapture && intent?.getBooleanExtra("mic", false) == true && !capturing &&
            Build.VERSION.SDK_INT >= 33 && android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) startMic(intent.getBooleanExtra("tv", false))
        if (!wantCapture) onCaptureState?.invoke(if (capturing) "mic_on" else "mic_classic")
        if (intent?.getBooleanExtra("float", false) == true) showOverlay()
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startCapture(code: Int, data: Intent) {
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(code, data) ?: throw IllegalStateException("no projection")
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopCapture(); onCaptureState?.invoke("capture_stopped") }
            }, main)
            projection = p
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(android.os.Process.myUid()) // never re-hear our own Thai voice
                .build()
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min, 16000 * 2))
                .setAudioPlaybackCaptureConfig(cfg).build()
            r.startRecording()
            record = r
            capturing = true
            micMode = false
            onCaptureState?.invoke("capture_on")
            loop(r)
        } catch (e: Exception) {
            onCaptureState?.invoke("capture_error")
            stopCapture()
        }
    }

    /** Record the microphone ourselves (Bluetooth headset mic when it's the call device). */
    @SuppressLint("MissingPermission")
    private fun startMic(tv: Boolean = false) {
        try {
            val am = getSystemService(android.media.AudioManager::class.java)
            val bt = am.communicationDevice?.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord(
                if (bt) android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION else android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 16000 * 2)
            )
            if (bt) am.communicationDevice?.let { r.setPreferredDevice(it) }
            if (tv) {
                // speech from a TV across the room: lift quiet voices and calm the background noise
                runCatching { if (android.media.audiofx.AutomaticGainControl.isAvailable()) android.media.audiofx.AutomaticGainControl.create(r.audioSessionId)?.enabled = true }
                runCatching { if (android.media.audiofx.NoiseSuppressor.isAvailable()) android.media.audiofx.NoiseSuppressor.create(r.audioSessionId)?.enabled = true }
            }
            r.startRecording()
            record = r
            capturing = true
            micMode = true
            loop(r)
        } catch (e: Exception) {
            capturing = false; record = null
        }
    }

    /** The recognizer couldn't take our audio: release the mic so it can use it directly. */
    fun stopMicCapture() { if (micMode) stopCapture() }

    private fun loop(r: AudioRecord) {
        Thread({
            val buf = ShortArray(1600) // 100 ms
            val bytes = ByteArray(3200)
            var last = 0L
            while (capturing) {
                val n = r.read(buf, 0, buf.size)
                if (n <= 0) continue
                for (i in 0 until n) { bytes[2 * i] = (buf[i].toInt() and 0xFF).toByte(); bytes[2 * i + 1] = (buf[i].toInt() shr 8).toByte() }
                try { sink?.write(bytes, 0, n * 2) } catch (_: Exception) { sink = null }
                var sum = 0.0
                for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
                val level = (sqrt(sum / n) / 6000.0).coerceIn(0.0, 1.0)
                if (level > 0.12) { loudMs += 100; val p = pitch(buf, n); if (p > 0) addF0(p) }
                val now = System.currentTimeMillis()
                if (now - last > 90) { last = now; onLevel?.invoke(level.toFloat()) }
            }
        }, "den-capture").start()
    }

    private fun stopCapture() {
        capturing = false
        try { record?.stop() } catch (_: Exception) {}
        record?.release(); record = null
        try { sink?.close() } catch (_: Exception) {}
        sink = null
        projection?.stop(); projection = null
        micMode = false
    }

    // ---- floating subtitle ----
    @SuppressLint("ClickableViewAccessibility")
    fun showOverlay() {
        main.post {
            if (overlay != null || !canOverlay(this)) return@post
            val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14f), dp(10f), dp(14f), dp(12f))
                background = GradientDrawable().apply {
                    setColor(Color.argb(215, 0, 0, 0)); cornerRadius = dp(16f).toFloat(); setStroke(dp(1.5f), oColor)
                }
            }
            val en = TextView(this).apply { setTextColor(Color.rgb(140, 170, 155)); textSize = 12f; maxLines = 2 }
            val th = TextView(this).apply { setTextColor(Color.WHITE); textSize = oSize; setShadowLayer(12f, 0f, 0f, oColor); text = "DEN พร้อมแปล…" ; maxLines = 3 }
            box.addView(en); box.addView(th)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = when (oPos) { "center" -> Gravity.CENTER; "bottom" -> Gravity.BOTTOM; else -> Gravity.TOP }
                y = if (oPos == "center") 0 else dp(if (oPos == "top") 56f else 90f); horizontalMargin = 0.03f
            }
            val wm = getSystemService(WindowManager::class.java)
            var startY = 0f; var startPos = 0
            box.setOnTouchListener { _, ev -> // drag up/down to move it out of the way
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> { startY = ev.rawY; startPos = lp.y }
                    MotionEvent.ACTION_MOVE -> { val d = (ev.rawY - startY).toInt(); lp.y = (if (lp.gravity == Gravity.BOTTOM) startPos - d else startPos + d).coerceAtLeast(0); wm.updateViewLayout(box, lp) }
                }
                true
            }
            try { wm.addView(box, lp); overlay = box; enText = en; thText = th } catch (_: Exception) {}
        }
    }

    fun hideOverlay() {
        main.post {
            overlay?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
            overlay = null; enText = null; thText = null
        }
    }

    fun setText(en: String, th: String) { main.post { enText?.text = en; thText?.text = th } }

    /** New look for the floating subtitle: rebuild it if it's showing. */
    fun restyle() { main.post { if (overlay != null) { hideOverlay(); showOverlay() } } }

    override fun onDestroy() {
        stopCapture()
        overlay?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        overlay = null
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        instance = null
        super.onDestroy()
    }
}

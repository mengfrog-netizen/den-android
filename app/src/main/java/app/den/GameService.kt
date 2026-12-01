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
            onCaptureState?.invoke("capture_on")
            Thread({
                val buf = ByteArray(3200) // 100 ms
                var last = 0L
                while (capturing) {
                    val n = r.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    try { sink?.write(buf, 0, n) } catch (_: Exception) { sink = null }
                    val now = System.currentTimeMillis()
                    if (now - last > 90) {
                        last = now
                        var sum = 0.0
                        var i = 0
                        while (i + 1 < n) { val v = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toDouble(); sum += v * v; i += 2 }
                        onLevel?.invoke((sqrt(sum / (n / 2)) / 6000.0).toFloat().coerceIn(0f, 1f))
                    }
                }
            }, "den-capture").start()
        } catch (e: Exception) {
            onCaptureState?.invoke("capture_error")
            stopCapture()
        }
    }

    private fun stopCapture() {
        capturing = false
        try { record?.stop() } catch (_: Exception) {}
        record?.release(); record = null
        try { sink?.close() } catch (_: Exception) {}
        sink = null
        projection?.stop(); projection = null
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
                    setColor(Color.argb(215, 0, 0, 0)); cornerRadius = dp(16f).toFloat(); setStroke(dp(1.5f), Color.rgb(57, 230, 138))
                }
            }
            val en = TextView(this).apply { setTextColor(Color.rgb(140, 170, 155)); textSize = 12f; maxLines = 2 }
            val th = TextView(this).apply { setTextColor(Color.WHITE); textSize = 20f; setShadowLayer(12f, 0f, 0f, Color.rgb(57, 230, 138)); text = "DEN พร้อมแปล…" ; maxLines = 3 }
            box.addView(en); box.addView(th)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.BOTTOM; y = dp(90f); horizontalMargin = 0.03f }
            val wm = getSystemService(WindowManager::class.java)
            var startY = 0f; var startPos = 0
            box.setOnTouchListener { _, ev -> // drag up/down to move it out of the way
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> { startY = ev.rawY; startPos = lp.y }
                    MotionEvent.ACTION_MOVE -> { lp.y = (startPos - (ev.rawY - startY)).toInt().coerceAtLeast(0); wm.updateViewLayout(box, lp) }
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

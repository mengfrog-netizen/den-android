package app.den

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Text-to-speech with the phone's voices (Thai + English accents).
 * Normal mode: speaks directly. BT mode (Game Mode): microphone = Bluetooth headset,
 * speech is rendered to a file and played on the built-in speaker.
 * Every utterance reports {type:"tts", id} when finished or cancelled.
 */
class SpeechOut(private val ctx: Context, private val emit: (String) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private val am = ctx.getSystemService(AudioManager::class.java)
    @Volatile private var ready = false
    @Volatile private var btMode = false
    private val outstanding: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private val files = ConcurrentHashMap<String, File>()
    private val playQueue = ArrayDeque<String>()
    private var player: MediaPlayer? = null

    private val tts: TextToSpeech = TextToSpeech(ctx) { status -> ready = status == TextToSpeech.SUCCESS }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                val id = utteranceId ?: return
                if (files.containsKey(id)) main.post { enqueuePlay(id) } else done(id)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                val id = utteranceId ?: return
                files.remove(id)?.delete()
                done(id)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                val id = utteranceId ?: return
                files.remove(id)?.delete()
                done(id)
            }
        })
    }

    private fun done(id: String) {
        if (outstanding.remove(id)) emit(JSONObject().put("type", "tts").put("id", id).toString())
    }

    fun hasVoice(lang: String): Boolean =
        ready && tts.isLanguageAvailable(Locale.forLanguageTag(lang)) >= TextToSpeech.LANG_AVAILABLE

    fun speak(id: String, text: String, lang: String, rate: Double, pitch: Double, queue: Boolean) {
        outstanding.add(id)
        if (!ready || text.isBlank()) { done(id); return }
        if (!queue) stop(keep = id)
        tts.setLanguage(Locale.forLanguageTag(lang))
        tts.setSpeechRate(rate.toFloat())
        tts.setPitch(pitch.toFloat())
        if (!btMode) {
            tts.speak(text, if (queue) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH, null, id)
        } else {
            val f = File(ctx.cacheDir, "tts_$id.wav")
            files[id] = f
            tts.synthesizeToFile(text, null, f, id)
        }
    }

    private fun speaker(): AudioDeviceInfo? =
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    private fun enqueuePlay(id: String) {
        playQueue.addLast(id)
        if (player == null) playNext()
    }

    private fun playNext() {
        val id = playQueue.removeFirstOrNull() ?: return
        val f = files.remove(id)
        if (f == null) { done(id); playNext(); return }
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(f.path)
                speaker()?.let { setPreferredDevice(it) }
                setOnCompletionListener {
                    it.release()
                    player = null
                    f.delete()
                    done(id)
                    playNext()
                }
                prepare()
                start()
            }
        } catch (e: Exception) {
            player?.release()
            player = null
            f.delete()
            done(id)
            playNext()
        }
    }

    /** Stop everything; every pending utterance except [keep] reports done so the page never waits forever. */
    fun stop(keep: String? = null) {
        tts.stop()
        main.post {
            player?.release()
            player = null
            playQueue.clear()
            files.values.forEach { it.delete() }
            files.clear()
        }
        synchronized(outstanding) { outstanding.toList() }.filter { it != keep }.forEach { done(it) }
    }

    fun setBtMode(on: Boolean): Boolean {
        if (!on) {
            am.clearCommunicationDevice()
            am.mode = AudioManager.MODE_NORMAL
            btMode = false
            return true
        }
        val bt = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: return false.also { btMode = false }
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        btMode = am.setCommunicationDevice(bt)
        if (!btMode) am.mode = AudioManager.MODE_NORMAL
        return btMode
    }

    fun release() {
        setBtMode(false)
        stop()
        tts.shutdown()
    }
}

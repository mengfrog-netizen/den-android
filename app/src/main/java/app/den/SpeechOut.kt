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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Speech output.
 *  - voice ""           → phone's default voice for the language
 *  - voice "dev:<name>" → a specific voice installed on the phone
 *  - voice "az:<name>"  → Microsoft Azure neural voice (user's own free key), e.g. az:th-TH-PremwadeeNeural
 * Normal phone voices speak directly. Neural voices, and everything in BT mode (Game Mode), are rendered
 * to a file and played in order; in BT mode playback is forced to the built-in speaker.
 * Every utterance reports {type:"tts", id, src} when finished or cancelled (src = "az" | "dev" | "fallback").
 */
class SpeechOut(private val ctx: Context, private val emit: (String) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val prefs = ctx.getSharedPreferences("den", Context.MODE_PRIVATE)
    private val net = Executors.newFixedThreadPool(2)
    @Volatile private var ready = false
    @Volatile private var btMode = false
    private val outstanding: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private val pending: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private val files = ConcurrentHashMap<String, File>()
    private val source = ConcurrentHashMap<String, String>()
    private val order = ArrayDeque<String>() // main thread only
    private var player: MediaPlayer? = null

    private val tts: TextToSpeech = TextToSpeech(ctx) { status -> ready = status == TextToSpeech.SUCCESS }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                val id = utteranceId ?: return
                if (pending.remove(id)) main.post { pump() } else done(id)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = failed(utteranceId)

            override fun onStop(utteranceId: String?, interrupted: Boolean) = failed(utteranceId)
        })
    }

    private fun failed(utteranceId: String?) {
        val id = utteranceId ?: return
        files.remove(id)?.delete()
        pending.remove(id)
        done(id)
        main.post { pump() }
    }

    private fun done(id: String) {
        if (outstanding.remove(id)) {
            emit(JSONObject().put("type", "tts").put("id", id).put("src", source.remove(id) ?: "dev").toString())
        }
    }

    fun hasVoice(lang: String): Boolean =
        ready && tts.isLanguageAvailable(Locale.forLanguageTag(lang)) >= TextToSpeech.LANG_AVAILABLE

    // ---------- settings ----------

    fun setAzure(key: String, region: String) {
        prefs.edit().putString("az_key", key.trim()).putString("az_region", region.trim().lowercase(Locale.US)).apply()
    }

    fun azureReady(): Boolean = !prefs.getString("az_key", "").isNullOrBlank()

    /** Voices installed on the phone for a language prefix ("th", "en"). */
    fun voices(lang: String): String {
        val out = JSONArray()
        if (!ready) return out.toString()
        try {
            tts.voices?.filter { it.locale.language == lang }?.sortedBy { it.name }?.forEach { v ->
                out.put(
                    JSONObject().put("name", v.name).put("locale", v.locale.toLanguageTag())
                        .put("online", v.isNetworkConnectionRequired).put("quality", v.quality)
                        .put("ok", v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true)
                )
            }
        } catch (_: Exception) {}
        return out.toString()
    }

    // ---------- speaking ----------

    fun speak(id: String, text: String, lang: String, rate: Double, pitch: Double, queue: Boolean, voice: String) {
        outstanding.add(id)
        if (text.isBlank()) { done(id); return }
        if (!queue) stop(keep = id)
        if (voice.startsWith("az:") && azureReady()) {
            source[id] = "az"
            pending.add(id)
            main.post { order.addLast(id) }
            net.execute {
                try {
                    val mp3 = azure(text, voice.removePrefix("az:"), lang, rate, pitch)
                    if (!outstanding.contains(id)) { pending.remove(id); return@execute }
                    val f = File(ctx.cacheDir, "tts_$id.mp3")
                    f.writeBytes(mp3)
                    files[id] = f
                    pending.remove(id)
                    main.post { pump() }
                } catch (e: Exception) {
                    // no internet / bad key / quota used up → phone voice so nothing goes silent
                    source[id] = "fallback"
                    if (outstanding.contains(id)) deviceToFile(id, text, lang, rate, pitch, "") else pending.remove(id)
                }
            }
            return
        }
        source[id] = "dev"
        if (!ready) { done(id); return }
        main.post {
            // while Game Mode captures phone audio, speak through our own player (excluded from the capture)
            if (!btMode && GameService.instance?.capturingNow != true && order.isEmpty() && player == null) {
                applyVoice(lang, rate, pitch, voice)
                tts.speak(text, if (queue) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH, null, id)
            } else {
                pending.add(id)
                order.addLast(id)
                deviceToFile(id, text, lang, rate, pitch, voice)
            }
        }
    }

    private fun applyVoice(lang: String, rate: Double, pitch: Double, voice: String) {
        tts.setLanguage(Locale.forLanguageTag(lang))
        if (voice.startsWith("dev:")) {
            val name = voice.removePrefix("dev:")
            try { tts.voices?.firstOrNull { it.name == name }?.let { tts.voice = it } } catch (_: Exception) {}
        }
        tts.setSpeechRate(rate.toFloat())
        tts.setPitch(pitch.toFloat())
    }

    private fun deviceToFile(id: String, text: String, lang: String, rate: Double, pitch: Double, voice: String) {
        main.post {
            if (!ready) { failed(id); return@post }
            pending.add(id)
            applyVoice(lang, rate, pitch, voice)
            val f = File(ctx.cacheDir, "tts_$id.wav")
            files[id] = f
            if (tts.synthesizeToFile(text, null, f, id) != TextToSpeech.SUCCESS) failed(id)
        }
    }

    private fun azure(text: String, voice: String, lang: String, rate: Double, pitch: Double): ByteArray {
        val key = prefs.getString("az_key", "") ?: ""
        val region = (prefs.getString("az_region", "") ?: "").ifBlank { "southeastasia" }
        val esc = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
        fun pct(v: Double) = ((v * 100).roundToInt()).let { if (it >= 0) "+$it%" else "$it%" }
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$lang'>" +
            "<voice name='$voice'><prosody rate='${pct(rate - 1)}' pitch='${pct((pitch - 1) / 2)}'>$esc</prosody></voice></speak>"
        val c = URL("https://$region.tts.speech.microsoft.com/cognitiveservices/v1").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 6000
            c.readTimeout = 12000
            c.doOutput = true
            c.setRequestProperty("Ocp-Apim-Subscription-Key", key)
            c.setRequestProperty("Content-Type", "application/ssml+xml")
            c.setRequestProperty("X-Microsoft-OutputFormat", "audio-24khz-48kbitrate-mono-mp3")
            c.setRequestProperty("User-Agent", "DEN")
            c.outputStream.use { it.write(ssml.toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) throw IllegalStateException("azure_${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun speaker(): AudioDeviceInfo? =
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    /** Plays the next finished file, in the order speak() was called. Main thread. */
    private fun pump() {
        if (player != null) return
        while (order.isNotEmpty()) {
            val id = order.first()
            val f = if (pending.contains(id)) null else files.remove(id)
            if (f != null) { order.removeFirst(); play(id, f); return }
            if (pending.contains(id)) return // still being made: wait for it
            order.removeFirst(); done(id)
        }
    }

    private fun play(id: String, f: File) {
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(f.path)
                if (btMode) speaker()?.let { setPreferredDevice(it) }
                setOnCompletionListener {
                    it.release()
                    player = null
                    f.delete()
                    done(id)
                    pump()
                }
                prepare()
                start()
            }
        } catch (e: Exception) {
            player?.release()
            player = null
            f.delete()
            done(id)
            pump()
        }
    }

    /** Stop everything; every pending utterance except [keep] reports done so the page never waits forever. */
    fun stop(keep: String? = null) {
        tts.stop()
        main.post {
            player?.release()
            player = null
            order.removeAll { it != keep }
            files.keys.filter { it != keep }.forEach { files.remove(it)?.delete() }
        }
        synchronized(pending) { pending.removeAll { it != keep } }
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
        net.shutdownNow()
        tts.shutdown()
    }
}

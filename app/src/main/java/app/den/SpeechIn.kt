package app.den

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONObject

/**
 * Android SpeechRecognizer exposed to the page.
 * Events: {type:"stt", kind:"partial"|"final", text, f0?} · {kind:"state", state, reason} · {kind:"error", code}
 *         {kind:"rms", v} · {kind:"engine", mode:"stream"|"classic", why?}
 * keep = true listens continuously (Game Mode / Song Mode).
 *
 * Game Mode "stream" engine: GameService records the audio itself (microphone or other apps) and pipes it
 * into the on-device recognizer with a segmented session, so listening never stops between sentences and
 * every phrase comes with the speaker's pitch (for male/female). If the phone can't do that, it falls back
 * to the classic recognizer that restarts after each sentence.
 */
class SpeechIn(private val act: Activity, private val emit: (String) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var keep = false
    private var stopping = false
    private var started = false
    private var lang = "en-US"

    private var streamMode = false        // current recognizer reads our pipe
    private var streamBroken = false      // this phone/language can't: use classic until the next start()
    private var pipeRead: ParcelFileDescriptor? = null
    private var lastRms = 0L
    private var lastPartial: String? = null
    private var fails = 0
    private var gotAnything = false

    init {
        GameService.onLevel = { v ->
            val now = System.currentTimeMillis()
            if (now - lastRms > 90) { lastRms = now; send(JSONObject().put("kind", "rms").put("v", v.toDouble())) }
        }
    }

    private fun send(o: JSONObject) = emit(o.put("type", "stt").toString())

    private fun f0(take: Boolean): Double {
        val svc = GameService.instance ?: return 0.0
        return if (take) svc.takeF0() else svc.peekF0()
    }

    private fun sendFinal(text: String) {
        val o = JSONObject().put("kind", "final").put("text", text)
        val f = f0(true); if (f > 0) o.put("f0", f)
        send(o)
    }

    fun start(language: String, keepListening: Boolean) {
        main.post {
            lang = language
            keep = keepListening
            stopping = false
            started = false
            fails = 0
            lastPartial = null
            streamBroken = false
            gotAnything = false
            if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                send(JSONObject().put("kind", "error").put("code", "not_granted"))
                return@post
            }
            if (!SpeechRecognizer.isRecognitionAvailable(act)) {
                send(JSONObject().put("kind", "error").put("code", "unavailable"))
                return@post
            }
            recognizer?.cancel()
            begin()
            main.removeCallbacks(watchdog)
            if (keep) main.postDelayed(watchdog, 4000)
        }
    }

    private fun wantStream(): Boolean {
        val svc = GameService.instance ?: return false
        return keep && !streamBroken && svc.capturingNow && Build.VERSION.SDK_INT >= 33 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(act)
    }

    private fun begin() {
        val stream = wantStream()
        if (stream != streamMode || recognizer == null) {
            recognizer?.destroy(); recognizer = null
            streamMode = stream
            recognizer = (if (stream) SpeechRecognizer.createOnDeviceSpeechRecognizer(act) else SpeechRecognizer.createSpeechRecognizer(act))
                .apply { setRecognitionListener(listener) }
            send(JSONObject().put("kind", "engine").put("mode", if (stream) "stream" else "classic"))
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
        if (stream) {
            val svc = GameService.instance!!
            try { pipeRead?.close() } catch (_: Exception) {}
            val p = ParcelFileDescriptor.createPipe()
            pipeRead = p[0]
            try { svc.sink?.close() } catch (_: Exception) {}
            svc.sink = ParcelFileDescriptor.AutoCloseOutputStream(p[1])
            intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, p[0])
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                // one long session cut into sentences, instead of stop-and-restart after every sentence
                .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        recognizer?.startListening(intent)
    }

    /** The stream engine can't be used here: go back to the classic recognizer (and give the mic back). */
    private fun fallBack(why: String) {
        if (!streamMode) return
        streamBroken = true
        GameService.instance?.stopMicCapture()
        send(JSONObject().put("kind", "engine").put("mode", "classic").put("why", why))
        recognizer?.destroy(); recognizer = null
        main.postDelayed({ if (!stopping) begin() }, 150)
    }

    // If loud audio keeps coming in but the recognizer never answers, the stream engine isn't working.
    private val watchdog = object : Runnable {
        override fun run() {
            if (stopping || !keep) return
            val svc = GameService.instance
            if (streamMode && svc != null && svc.loudMs > 12000 && !gotAnything) fallBack("silent")
            main.postDelayed(this, 3000)
        }
    }

    private fun finish(reason: String) {
        main.removeCallbacks(watchdog)
        if (started) send(JSONObject().put("kind", "state").put("state", "idle").put("reason", reason))
        started = false
    }

    private fun next() {
        if (keep && !stopping) main.postDelayed({ if (!stopping) begin() }, 40)
        else finish(if (stopping) "stopped" else "ended")
    }

    private fun heard() { gotAnything = true; fails = 0; GameService.instance?.loudMs = 0 }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!started) {
                started = true
                send(JSONObject().put("kind", "state").put("state", "listening"))
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!text.isNullOrBlank()) {
                heard(); lastPartial = text
                val o = JSONObject().put("kind", "partial").put("text", text)
                val f = f0(false); if (f > 0) o.put("f0", f)
                send(o)
            }
        }

        // Stream engine: one sentence finished, the session keeps listening.
        override fun onSegmentResults(segmentResults: Bundle) {
            val text = segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!text.isNullOrBlank()) { heard(); sendFinal(text) }
            lastPartial = null
        }

        override fun onEndOfSegmentedSession() { lastPartial = null; next() }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!text.isNullOrBlank()) { heard(); sendFinal(text) }
            else lastPartial?.let { if (it.isNotBlank()) sendFinal(it) }
            lastPartial = null
            next()
        }

        override fun onError(error: Int) {
            val silence = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            val langMissing = Build.VERSION.SDK_INT >= 31 &&
                (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
            // A long sentence can end in an error before its final result: still translate what was heard.
            lastPartial?.let { if (it.isNotBlank()) sendFinal(it) }
            lastPartial = null
            if (streamMode && keep && !stopping) {
                if (langMissing && Build.VERSION.SDK_INT >= 33) {
                    // ask Android to fetch the offline language pack for next time, use the classic engine now
                    runCatching { recognizer?.triggerModelDownload(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)) }
                    fallBack("lang"); return
                }
                if (!gotAnything && !silence) { fails++; if (fails >= 3) { fallBack("error"); return } }
            }
            if (!silence) { recognizer?.destroy(); recognizer = null } // rebuild after a real failure
            val fatal = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || langMissing
            if (keep && !stopping && !fatal) {
                // Continuous mode: never give up on a passing error, just restart.
                if (silence) fails = 0 else fails++
                if (fails > 25) { finish("error"); return } // something is really broken
                val wait = if (silence) 40L else minOf(3000L, 250L * fails + (if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 400L else 0L))
                main.postDelayed({ if (!stopping) begin() }, wait)
                return
            }
            if (!started) {
                send(JSONObject().put("kind", "error").put("code", when {
                    error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "not_granted"
                    langMissing -> "lang"
                    else -> "error"
                }))
                return
            }
            finish(if (stopping) "stopped" else if (silence) "ended" else "error")
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            if (streamMode) return // the capture thread reports the level itself
            val now = System.currentTimeMillis()
            if (now - lastRms > 90) { lastRms = now; send(JSONObject().put("kind", "rms").put("v", ((rmsdB + 2f) / 12f).coerceIn(0f, 1f).toDouble())) }
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    fun stop() {
        main.post {
            stopping = true
            main.removeCallbacks(watchdog)
            try { GameService.instance?.sink?.close() } catch (_: Exception) {} // ends a segmented session
            if (!started) return@post
            recognizer?.stopListening()
            main.postDelayed({ finish("stopped") }, 1500)
        }
    }

    fun release() {
        main.post {
            recognizer?.destroy()
            recognizer = null
        }
    }
}

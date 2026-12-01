package app.den

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONObject

/**
 * Android SpeechRecognizer exposed to the page.
 * Events: {type:"stt", kind:"partial"|"final", text} · {kind:"state", state:"listening"|"idle", reason} · {kind:"error", code}
 * keep = true restarts automatically after each phrase (Game Mode / Song Mode).
 */
class SpeechIn(private val act: Activity, private val emit: (String) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var keep = false
    private var stopping = false
    private var started = false
    private var lang = "en-US"

    private fun send(o: JSONObject) = emit(o.put("type", "stt").toString())

    fun start(language: String, keepListening: Boolean) {
        main.post {
            lang = language
            keep = keepListening
            stopping = false
            started = false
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
        }
    }

    private fun begin() {
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(act).apply { setRecognitionListener(listener) }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
        recognizer?.startListening(intent)
    }

    private fun finish(reason: String) {
        if (started) send(JSONObject().put("kind", "state").put("state", "idle").put("reason", reason))
        started = false
    }

    private fun next() {
        if (keep && !stopping) main.postDelayed({ if (!stopping) begin() }, 40)
        else finish(if (stopping) "stopped" else "ended")
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!started) {
                started = true
                send(JSONObject().put("kind", "state").put("state", "listening"))
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!text.isNullOrBlank()) send(JSONObject().put("kind", "partial").put("text", text))
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!text.isNullOrBlank()) send(JSONObject().put("kind", "final").put("text", text))
            next()
        }

        override fun onError(error: Int) {
            val silenceErr = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (!silenceErr) { recognizer?.destroy(); recognizer = null } // rebuild after a real failure
            if (!started) {
                val code = if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) "not_granted" else "error"
                if (keep && !stopping && code != "not_granted") {
                    main.postDelayed({ if (!stopping) begin() }, 400)
                } else {
                    send(JSONObject().put("kind", "error").put("code", code))
                }
                return
            }
            val silence = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (keep && !stopping && silence) main.postDelayed({ if (!stopping) begin() }, 40)
            else finish(if (stopping) "stopped" else if (silence) "ended" else "error")
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    fun stop() {
        main.post {
            stopping = true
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

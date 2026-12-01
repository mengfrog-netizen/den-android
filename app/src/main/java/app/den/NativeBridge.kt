package app.den

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Methods callable from JavaScript as window.DENNative.*; results come back as DENBus events. */
class NativeBridge(private val act: MainActivity) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefs = act.getSharedPreferences("den", Context.MODE_PRIVATE)
    private val models = ModelStore(act)
    private val llm = LlmEngine(act)
    private val speechIn = SpeechIn(act) { act.emit(it) }
    private val speechOut = SpeechOut(act) { act.emit(it) }
    private val mt = FastMT { act.emit(it) }
    private val textReader = TextReader { act.emit(it) }
    @Volatile private var pickKey: String? = null

    private fun event(type: String) = JSONObject().put("type", type)

    // ---------- model management ----------

    @JavascriptInterface
    fun status(): String {
        val o = JSONObject()
        val m = JSONObject()
        for (key in models.keys()) m.put(key, models.state(key))
        o.put("models", m)
        o.put("loaded", llm.loadedKey ?: JSONObject.NULL)
        o.put("loading", llm.loading)
        o.put("backend", llm.backendName)
        o.put("error", llm.lastError ?: JSONObject.NULL)
        return o.toString()
    }

    @JavascriptInterface
    fun download(key: String): String = models.download(key)

    // ---------- instant translation (ML Kit) ----------

    @JavascriptInterface
    fun mtPrepare(pair: String) = act.runOnUiThread { mt.prepare(pair) }

    @JavascriptInterface
    fun mtReady(pair: String): Boolean = mt.isReady(pair)

    @JavascriptInterface
    fun mtTranslate(id: String, pair: String, text: String) = act.runOnUiThread { mt.translate(id, pair, text) }

    // ---------- Game Mode service: background, floating subtitles, phone audio ----------

    /** src = "mic" | "phone". Starts the foreground service (and asks for audio capture for "phone"). */
    /** TV setup: is a Bluetooth headphone / earbud connected for the Thai voice? */
    @JavascriptInterface
    fun btAudio(): Boolean = act.getSystemService(android.media.AudioManager::class.java)
        .getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
        .any { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET }

    @JavascriptInterface
    fun gameStartTv(src: String, float: Boolean, tv: Boolean) {
        if (src != "phone") {
            act.startForegroundService(android.content.Intent(act, GameService::class.java).putExtra("float", float).putExtra("mic", true).putExtra("tv", tv))
        } else gameStart(src, float)
    }

    @JavascriptInterface
    fun gameStart(src: String, float: Boolean) {
        if (src == "phone") {
            if (android.os.Build.VERSION.SDK_INT < 33) { act.emit("{\"type\":\"game\",\"state\":\"capture_unsupported\"}"); return }
            act.requestCapture(float)
        } else {
            act.startForegroundService(android.content.Intent(act, GameService::class.java).putExtra("float", float).putExtra("mic", true))
        }
    }

    @JavascriptInterface
    fun gameStop() { act.stopService(android.content.Intent(act, GameService::class.java)) }

    @JavascriptInterface
    fun canOverlay(): Boolean = GameService.canOverlay(act)

    @JavascriptInterface
    fun askOverlay() {
        act.runOnUiThread {
            act.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + act.packageName)))
        }
    }

    @JavascriptInterface
    fun overlay(on: Boolean) { GameService.instance?.let { if (on) it.showOverlay() else it.hideOverlay() } }

    @JavascriptInterface
    fun overlayText(en: String, th: String) { GameService.instance?.setText(en, th) }

    @JavascriptInterface
    fun overlayStyle(pos: String, size: Double, color: String) {
        val changed = pos != GameService.oPos || size.toFloat() != GameService.oSize
        GameService.oPos = pos; GameService.oSize = size.toFloat()
        runCatching { GameService.oColor = android.graphics.Color.parseColor(color) }
        if (changed) GameService.instance?.restyle()
    }

    /** Read text in a picture (photo of a TV / screenshot). lang = "en" | "zh" | "ja". */
    @JavascriptInterface
    fun ocr(id: String, base64: String, lang: String) = textReader.read(id, base64, lang)

    /** Daily practice reminder; time as "HH:MM". */
    @JavascriptInterface
    fun setReminder(on: Boolean, time: String) {
        val p = time.split(":")
        Reminder.set(act, on, p.getOrNull(0)?.toIntOrNull() ?: 19, p.getOrNull(1)?.toIntOrNull() ?: 0)
    }

    // ---------- in-app updates ----------
    @JavascriptInterface
    fun updateCheck() = act.updater.check()

    @JavascriptInterface
    fun updateInstall() = act.updater.install()

    @JavascriptInterface
    fun appVersion(): String = act.updater.currentName()

    /** Keep the screen on (Game Mode / Song Mode listening). */
    @JavascriptInterface
    fun keepAwake(on: Boolean) {
        act.runOnUiThread {
            if (on) act.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else act.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @JavascriptInterface
    fun cancelDownload(key: String) = models.cancel(key)

    @JavascriptInterface
    fun deleteModel(key: String) {
        if (llm.loadedKey == key) llm.close()
        models.delete(key)
    }

    @JavascriptInterface
    fun pickModel(key: String) {
        pickKey = key
        act.runOnUiThread { act.pickModel.launch(arrayOf("*/*")) }
    }

    fun onModelPicked(uri: Uri?) {
        val key = pickKey ?: return
        if (uri == null) return
        act.emit(event("model").put("event", "importing").toString())
        scope.launch(Dispatchers.IO) {
            val ok = models.importFrom(uri, key)
            act.emit(event("model").put("event", if (ok) "imported" else "import_failed").toString())
        }
    }

    @JavascriptInterface
    fun load(key: String, backend: String) {
        val file = models.file(key) ?: return
        prefs.edit().putString("model", key).putString("backend", backend).apply()
        scope.launch {
            act.emit(event("model").put("event", "loading").toString())
            try {
                llm.load(file.path, backend, key)
                act.emit(event("model").put("event", "loaded").put("key", key).put("backend", llm.backendName).toString())
            } catch (t: Throwable) {
                act.emit(event("model").put("event", "error").put("message", t.message ?: t.toString()).toString())
            }
        }
    }

    /** Load the last used model on start-up, if its file is present. */
    @JavascriptInterface
    fun autoload() {
        val key = prefs.getString("model", null) ?: return
        if (llm.loadedKey != null || llm.loading) return
        if (models.isReady(key)) load(key, prefs.getString("backend", "gpu") ?: "gpu")
    }

    @JavascriptInterface
    fun generate(id: String, prompt: String, tier: String) {
        scope.launch {
            try {
                val text = llm.generate(prompt, if (tier == "quick") 0.6 else 0.8)
                act.emit(event("gen").put("id", id).put("ok", true).put("text", text).toString())
            } catch (t: Throwable) {
                val code = if (t.message == "model_not_loaded") "no_model" else "local"
                act.emit(event("gen").put("id", id).put("ok", false).put("code", code).put("text", t.message ?: t.toString()).toString())
            }
        }
    }

    // ---------- speech ----------

    @JavascriptInterface
    fun listenStart(lang: String, keep: Boolean) = speechIn.start(lang, keep)

    @JavascriptInterface
    fun listenStop() = speechIn.stop()

    @JavascriptInterface
    fun speak(id: String, text: String, lang: String, rate: Double, pitch: Double, queue: Boolean) =
        speechOut.speak(id, text, lang, rate, pitch, queue, "")

    /** Like speak() with a chosen voice: "", "dev:<phone voice name>" or "az:<Azure neural voice>". */
    @JavascriptInterface
    fun speakV(id: String, text: String, lang: String, rate: Double, pitch: Double, queue: Boolean, voice: String) =
        speechOut.speak(id, text, lang, rate, pitch, queue, voice)

    @JavascriptInterface
    fun voices(lang: String): String = speechOut.voices(lang)

    /** The key stays on this phone only (app storage), never in the source code. */
    @JavascriptInterface
    fun setAzure(key: String, region: String) = speechOut.setAzure(key, region)

    @JavascriptInterface
    fun azureReady(): Boolean = speechOut.azureReady()

    @JavascriptInterface
    fun openTtsSettings() {
        act.runOnUiThread {
            try { act.startActivity(android.content.Intent("com.android.settings.TTS_SETTINGS")) }
            catch (e: Exception) { act.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS)) }
        }
    }

    @JavascriptInterface
    fun ttsStop() = speechOut.stop()

    @JavascriptInterface
    fun hasVoice(lang: String): Boolean = speechOut.hasVoice(lang)

    /** Game Mode: microphone from the Bluetooth headset, voice out of the phone speaker. */
    @JavascriptInterface
    fun btMode(on: Boolean): Boolean = speechOut.setBtMode(on)

    /** Colour behind the status bar / gesture bar so it matches the current screen. */
    @JavascriptInterface
    fun setBarColor(hex: String) {
        act.runOnUiThread { runCatching { act.root.setBackgroundColor(android.graphics.Color.parseColor(hex)) } }
    }

    // ---------- files ----------

    @JavascriptInterface
    fun saveText(name: String, text: String): Boolean = try {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/json")
        }
        val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri == null) false else {
            act.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
            true
        }
    } catch (e: Exception) {
        false
    }

    fun release() {
        llm.close()
        speechIn.release()
        mt.close()
        speechOut.release()
        scope.cancel()
    }
}

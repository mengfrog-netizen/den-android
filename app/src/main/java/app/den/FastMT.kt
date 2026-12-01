package app.den

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject

/**
 * Instant on-device EN→TH / TH→EN translation (Google ML Kit, ~30 MB language pack per language,
 * downloaded once). Much faster than the LLM (tens of ms), used by Game Mode's "instant" mode.
 * Events: {type:"mt", id, ok, text} · {type:"mtstate", pair, state:"ready"|"downloading"|"error"}
 */
class FastMT(private val emit: (String) -> Unit) {
    private val clients = HashMap<String, Translator>()
    private val ready = HashSet<String>()

    private fun client(pair: String): Translator = clients.getOrPut(pair) {
        // pair like "en-th", "zh-th", "ja-th", "th-zh"
        val parts = pair.split("-")
        val src = TranslateLanguage.fromLanguageTag(parts.getOrNull(0) ?: "en") ?: TranslateLanguage.ENGLISH
        val dst = TranslateLanguage.fromLanguageTag(parts.getOrNull(1) ?: "th") ?: TranslateLanguage.THAI
        Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(dst).build())
    }

    private fun state(pair: String, s: String) =
        emit(JSONObject().put("type", "mtstate").put("pair", pair).put("state", s).toString())

    fun isReady(pair: String) = ready.contains(pair)

    fun prepare(pair: String) {
        if (ready.contains(pair)) { state(pair, "ready"); return }
        state(pair, "downloading")
        client(pair).downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { ready.add(pair); state(pair, "ready") }
            .addOnFailureListener { state(pair, "error") }
    }

    fun translate(id: String, pair: String, text: String) {
        client(pair).translate(text)
            .addOnSuccessListener { out ->
                ready.add(pair)
                emit(JSONObject().put("type", "mt").put("id", id).put("ok", true).put("text", out).toString())
            }
            .addOnFailureListener { e ->
                emit(JSONObject().put("type", "mt").put("id", id).put("ok", false).put("text", e.message ?: "mt_error").toString())
            }
    }

    fun close() { clients.values.forEach { it.close() }; clients.clear() }
}

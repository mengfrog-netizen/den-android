package app.den

import android.graphics.BitmapFactory
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject

/** On-device OCR (Google ML Kit via Play services). Event: {type:"ocr", id, ok, lines:[...]} */
class TextReader(private val emit: (String) -> Unit) {
    fun read(id: String, base64: String, lang: String) {
        try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IllegalArgumentException("bad image")
            val client = when (lang) {
                "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }
            client.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { r ->
                    val lines = JSONArray()
                    val boxes = JSONArray()
                    val w = bmp.width.toDouble(); val h = bmp.height.toDouble()
                    // one block = one speech bubble / sign / menu item, read in on-screen order
                    r.textBlocks.sortedWith(compareBy({ it.boundingBox?.top ?: 0 }, { it.boundingBox?.left ?: 0 }))
                        .forEach { b ->
                            val t = b.lines.joinToString(" ") { it.text }.trim()
                            if (t.length > 1) {
                                lines.put(t)
                                val bb = b.boundingBox
                                // position as a fraction of the picture, for labels drawn over the camera view
                                boxes.put(JSONObject().put("t", t)
                                    .put("x", (bb?.left ?: 0) / w).put("y", (bb?.top ?: 0) / h)
                                    .put("w", (bb?.width() ?: 0) / w).put("h", (bb?.height() ?: 0) / h))
                            }
                        }
                    emit(JSONObject().put("type", "ocr").put("id", id).put("ok", true).put("lines", lines).put("boxes", boxes).toString())
                    client.close()
                }
                .addOnFailureListener { e ->
                    emit(JSONObject().put("type", "ocr").put("id", id).put("ok", false).put("text", e.message ?: "ocr_error").toString())
                    client.close()
                }
        } catch (e: Exception) {
            emit(JSONObject().put("type", "ocr").put("id", id).put("ok", false).put("text", e.message ?: "ocr_error").toString())
        }
    }
}

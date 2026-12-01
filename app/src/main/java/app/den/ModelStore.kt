package app.den

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.StatFs
import org.json.JSONObject
import java.io.File

/** Downloads Gemma 4 model files from Hugging Face into the app's private storage. */
class ModelStore(private val ctx: Context) {

    data class Spec(val file: String, val url: String, val minBytes: Long)

    private val specs = linkedMapOf(
        "e2b" to Spec(
            "gemma-4-E2B-it.litertlm",
            "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            2_580_000_000L
        ),
        "e4b" to Spec(
            "gemma-4-E4B-it.litertlm",
            "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
            3_650_000_000L
        ),
    )

    private val dm = ctx.getSystemService(DownloadManager::class.java)
    private val prefs = ctx.getSharedPreferences("den_dl", Context.MODE_PRIVATE)

    fun keys(): Set<String> = specs.keys

    private fun dir(): File = File(ctx.getExternalFilesDir(null), "models").apply { mkdirs() }

    fun file(key: String): File? = specs[key]?.let { File(dir(), it.file) }

    fun isReady(key: String): Boolean {
        val f = file(key) ?: return false
        return !isDownloading(key) && f.exists() && f.length() >= (specs[key]?.minBytes ?: 0L)
    }

    /** Starts the download. Returns "ok", or "no_space:<bytes needed>" when storage is too low. */
    fun download(key: String): String {
        val spec = specs[key] ?: return "unknown"
        val free = StatFs(dir().path).availableBytes
        val need = spec.minBytes + 800_000_000L // model + room for the app to keep working
        if (free < need) return "no_space:$need"
        cancel(key)
        file(key)?.delete()
        val request = DownloadManager.Request(Uri.parse(spec.url))
            .setTitle("DEN: ${spec.file}")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, "models", spec.file)
            .setAllowedOverMetered(true)
        prefs.edit().putLong(key, dm.enqueue(request)).apply()
        return "ok"
    }

    fun cancel(key: String) {
        val id = prefs.getLong(key, -1)
        if (id >= 0) dm.remove(id)
        prefs.edit().remove(key).apply()
    }

    fun delete(key: String) {
        cancel(key)
        file(key)?.delete()
    }

    private fun isDownloading(key: String): Boolean {
        val id = prefs.getLong(key, -1)
        if (id < 0) return false
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) return false
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            return status == DownloadManager.STATUS_RUNNING ||
                status == DownloadManager.STATUS_PENDING ||
                status == DownloadManager.STATUS_PAUSED
        }
    }

    fun state(key: String): JSONObject {
        val o = JSONObject()
        val id = prefs.getLong(key, -1)
        var downloading = false
        if (id >= 0) {
            dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
                if (c.moveToFirst()) {
                    val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    o.put("bytes", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)))
                    o.put("total", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)))
                    when (status) {
                        DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED ->
                            downloading = true
                        DownloadManager.STATUS_FAILED -> o.put("failed", true)
                    }
                }
            }
        }
        val f = file(key)
        o.put("downloading", downloading)
        o.put("size", if (f != null && f.exists()) f.length() else 0L)
        o.put("downloaded", isReady(key))
        return o
    }

    /** Fallback: copy a .litertlm file the user downloaded manually. */
    fun importFrom(uri: Uri, key: String): Boolean = try {
        val target = file(key) ?: throw IllegalArgumentException(key)
        cancel(key)
        ctx.contentResolver.openInputStream(uri)!!.use { input ->
            target.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
        }
        true
    } catch (e: Exception) {
        false
    }
}

package app.den

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app updates from this app's GitHub release ("latest"): version.json says which build is there,
 * DEN.apk is streamed straight into Android's package installer.
 * Events: {type:"update", state:"available"|"none"|"error"|"downloading"|"installing"|"need_permission"|"failed"|"done", ...}
 */
class Updater(private val act: MainActivity) {
    companion object {
        const val BASE = "https://github.com/mengfrog-netizen/den-android/releases/download/latest/"
        const val ACTION = "app.den.UPDATE_STATUS"
    }

    @Volatile private var busy = false

    private fun emit(o: JSONObject) = act.emit(o.put("type", "update").toString())

    fun currentCode(): Long = act.packageManager.getPackageInfo(act.packageName, 0).longVersionCode
    fun currentName(): String = act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: ""

    private fun open(url: String): HttpURLConnection {
        var u = URL(url)
        repeat(5) { // follow GitHub's redirect to its file host
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 10000
            c.readTimeout = 20000
            c.setRequestProperty("User-Agent", "DEN-updater")
            val code = c.responseCode
            if (code in 300..399) { u = URL(u, c.getHeaderField("Location")); c.disconnect() } else return c
        }
        throw IllegalStateException("too_many_redirects")
    }

    fun check() {
        Thread {
            try {
                val c = open(BASE + "version.json?t=" + System.currentTimeMillis())
                if (c.responseCode != 200) throw IllegalStateException("http_" + c.responseCode)
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                val code = j.optLong("code")
                val name = j.optString("name")
                val o = JSONObject().put("current", currentName()).put("name", name).put("code", code).put("notes", j.optString("notes"))
                emit(o.put("state", if (code > currentCode()) "available" else "none"))
            } catch (e: Exception) {
                emit(JSONObject().put("state", "error").put("msg", e.message ?: "error"))
            }
        }.start()
    }

    fun install() {
        if (busy) return
        if (!act.packageManager.canRequestPackageInstalls()) {
            emit(JSONObject().put("state", "need_permission"))
            act.runOnUiThread {
                act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
            }
            return
        }
        busy = true
        Thread {
            var session: PackageInstaller.Session? = null
            try {
                val c = open(BASE + "DEN.apk?t=" + System.currentTimeMillis())
                if (c.responseCode != 200) throw IllegalStateException("http_" + c.responseCode)
                val total = c.contentLengthLong
                val pi = act.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    .apply {
                        setAppPackageName(act.packageName); if (total > 0) setSize(total)
                        // once DEN has installed itself, later updates can go through without the extra tap
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                val id = pi.createSession(params)
                session = pi.openSession(id)
                session.openWrite("DEN.apk", 0, if (total > 0) total else -1).use { out ->
                    c.inputStream.use { inp ->
                        val buf = ByteArray(256 * 1024)
                        var done = 0L
                        var lastPct = -1
                        while (true) {
                            val n = inp.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != lastPct && pct % 5 == 0) { lastPct = pct; emit(JSONObject().put("state", "downloading").put("pct", pct)) }
                        }
                    }
                    session.fsync(out)
                }
                emit(JSONObject().put("state", "installing"))
                val pending = PendingIntent.getActivity(
                    act, 3, Intent(act, MainActivity::class.java).setAction(ACTION),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(pending.intentSender)
                session.close()
            } catch (e: Exception) {
                session?.abandon()
                emit(JSONObject().put("state", "failed").put("msg", e.message ?: "error"))
            } finally {
                busy = false
            }
        }.start()
    }

    /** Called with the installer's status (MainActivity.onNewIntent). */
    fun onStatus(intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) act.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> emit(JSONObject().put("state", "done"))
            else -> emit(JSONObject().put("state", "failed").put("msg", intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelled"))
        }
    }
}

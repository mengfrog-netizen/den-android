package app.den

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader

/** Hosts the DEN web UI (assets/www/index.html) and exposes native features as window.DENNative. */
class MainActivity : ComponentActivity() {

    lateinit var webView: WebView
    lateinit var bridge: NativeBridge
    lateinit var root: FrameLayout
    lateinit var updater: Updater
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileCallback = null
    }

    val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        bridge.onModelPicked(uri)
    }

    private var pendingFloat = false
    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK && res.data != null) {
            startForegroundService(
                Intent(this, GameService::class.java).putExtra("capture", true)
                    .putExtra("code", res.resultCode).putExtra("data", res.data).putExtra("float", pendingFloat)
            )
        } else emit("{\"type\":\"game\",\"state\":\"capture_denied\"}")
    }

    /** Ask Android for permission to capture the audio of other apps (shows the system dialog). */
    fun requestCapture(float: Boolean) {
        pendingFloat = float
        runOnUiThread {
            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            capture.launch(mpm.createScreenCaptureIntent())
        }
    }

    // camera for "ส่องกล้องแปล" (the page asks through getUserMedia)
    private var camRequest: PermissionRequest? = null
    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        camRequest?.let { if (ok) it.grant(it.resources) else it.deny() }
        camRequest = null
    }

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this)
        // Keep the page clear of the status bar, gesture bar and keyboard (Android 15 draws edge-to-edge).
        root = FrameLayout(this).apply { setBackgroundColor(0xFF244DA8.toInt()) }
        root.addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars = false
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == "appassets.androidplatform.net") return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    if (!request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) { request.deny(); return@runOnUiThread }
                    if (checkSelfPermission(Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    else { camRequest = request; camPerm.launch(Manifest.permission.CAMERA) }
                }
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val type = params.acceptTypes
                    .flatMap { it.split(",") }
                    .map { it.trim() }
                    .firstOrNull { it.contains("/") } ?: "*/*"
                pickFile.launch(type)
                return true
            }
        }

        updater = Updater(this)
        bridge = NativeBridge(this)
        webView.addJavascriptInterface(bridge, "DENNative")

        permissions.launch(
            if (android.os.Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
            else arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT)
        )
        GameService.onCaptureState = { st -> emit("{\"type\":\"game\",\"state\":\"$st\"}") }
        // Back button: let the page close the chat / go back to Home first; leave the app only from Home.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("(window.DENBack&&window.DENBack())?'1':'0'") { handled ->
                    if (handled?.contains("1") != true) {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    /** Send an event object (JSON) to the page: window.DENBus.emit({...}). */
    fun emit(json: String) {
        runOnUiThread {
            webView.evaluateJavascript("window.DENBus&&window.DENBus.emit($json)", null)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Updater.ACTION) updater.onStatus(intent)
    }

    override fun onDestroy() {
        stopService(Intent(this, GameService::class.java))
        bridge.release()
        webView.destroy()
        super.onDestroy()
    }
}

package capital.ironveil.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.Toast
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout

/** The Ironveil app: the members' view (same sign-in as the website) plus alerts in the phone's notification bar. */
class MainActivity : ComponentActivity() {
    companion object {
        val LOGIN_HOSTS = listOf("upstox.com", "zerodha.com", "kite.trade", "angelone.in", "dhan.co", "fyers.in")
    }

    private lateinit var web: WebView
    private lateinit var swipe: SwipeRefreshLayout
    private val base = BuildConfig.BASE_URL

    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // <input type="file"> (holdings upload): the WebView needs the app to open the phone's file picker
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        fileCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileCallback = null
    }

    /** Saves a small text file (e.g. the holdings template) to the phone's Downloads folder. */
    private fun saveToDownloads(name: String, bytes: ByteArray, mime: String) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("no uri")
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                java.io.File(dir, name).writeBytes(bytes)
            }
            Toast.makeText(this, "Saved $name to Downloads", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't save the file", Toast.LENGTH_LONG).show()
        }
    }

    inner class Native {
        @JavascriptInterface
        fun saveText(name: String, text: String) = runOnUiThread { saveToDownloads(name.replace("/", "_"), text.toByteArray(), "text/csv") }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Alerts.createChannel(this)
        Alerts.schedule(this)

        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#17202A"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = settings.userAgentString + " IronveilApp/" + BuildConfig.VERSION_NAME
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url.toString()
                    if (url.startsWith(base)) return false
                    // broker sign-in pages (read-only portfolio links) stay inside the app so the user lands back here
                    val host = request.url.host ?: ""
                    if (LOGIN_HOSTS.any { host == it || host.endsWith(".$it") }) return false
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))  // other sites open in the browser
                    return true
                }

                override fun onPageFinished(view: WebView, url: String) {
                    swipe.isRefreshing = false
                    CookieManager.getInstance().flush()  // keep the sign-in for the background alert check
                }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                return try {
                    pickFile.launch(arrayOf("application/pdf", "text/csv", "text/comma-separated-values", "text/plain",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/vnd.ms-excel", "*/*"))
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }
        web.addJavascriptInterface(Native(), "IronveilNative")
        web.setDownloadListener { url, _, _, mime, _ ->
            if (url.startsWith("data:")) {
                val comma = url.indexOf(',')
                val meta = url.substring(5, comma)
                val payload = url.substring(comma + 1)
                val bytes = if (meta.contains(";base64")) Base64.decode(payload, Base64.DEFAULT) else Uri.decode(payload).toByteArray()
                saveToDownloads("ironveil-download.csv", bytes, mime ?: "text/csv")
            } else {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)

        swipe = SwipeRefreshLayout(this).apply {
            addView(web, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            isEnabled = false  // no pull-to-refresh: the app refreshes itself, and pinch-zooming charts no longer reloads the page
            // only pull-to-refresh when the page is scrolled to the top
            setOnChildScrollUpCallback { _, _ -> web.scrollY > 0 }
        }
        setContentView(swipe)

        val target = intent?.getStringExtra("open")?.let { base + it } ?: savedInstanceState?.getString("url") ?: "$base/#/plan"
        web.loadUrl(target)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("open")?.let { web.loadUrl(base + it) }
    }

    override fun onResume() {
        super.onResume()
        Alerts.checkNow(this)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.url?.let { outState.putString("url", it) }
    }
}

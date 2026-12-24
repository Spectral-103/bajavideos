package com.luis.bajavideos

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.URLUtil
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONTokener
import kotlin.concurrent.thread

private const val MAX_HTML = 3_000_000
private const val LOADING = "Cargando página..."
private const val NO_VIDEOS = "Aún no hay videos. Dale play en la página para detectarlos."

class MainActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var web: WebView
    private lateinit var list: ListView
    private lateinit var adapter: VideoAdapter

    // Se leen desde los hilos de red del WebView, donde no se puede tocar el WebView.
    private lateinit var userAgent: String
    @Volatile private var pageUrl = ""

    private var message = "Pega un enlace para abrir la página"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        input = EditText(this).apply {
            hint = "Pega el enlace aquí"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, _, _ -> openInput(); true }
        }
        val go = Button(this).apply {
            text = "Abrir"
            setOnClickListener { openInput() }
        }
        val pad = (12 * resources.displayMetrics.density).toInt()
        status = TextView(this).apply { setPadding(pad, pad / 2, pad, pad / 2) }
        adapter = VideoAdapter()
        list = ListView(this).apply {
            this.adapter = this@MainActivity.adapter
            visibility = View.GONE
            setOnItemClickListener { _, _, position, _ -> onVideoTapped(position) }
        }
        web = createWebView()

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(LinearLayout(context).apply {
                addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(go)
            })
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 2f))
            addView(status)
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        showStatus()

        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        // Las peticiones hechas por service workers no pasan por el WebViewClient.
        ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                inspect(request)
                return null
            }
        })
    }

    override fun onPause() {
        ServiceWorkerController.getInstance().setServiceWorkerClient(null)
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Sin AndroidX es la forma compatible con minSdk 29")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        input.setText(VideoFinder.firstLink(shared) ?: shared)
        openInput()
    }

    private fun openInput() {
        val text = input.text.toString().trim()
        val link = VideoFinder.firstLink(text)
            ?: text.takeIf { '.' in it && ' ' !in it && ':' !in it }?.let { "https://$it" }
        if (link == null) {
            Toast.makeText(this, "Escribe un enlace válido", Toast.LENGTH_SHORT).show()
            return
        }
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        web.requestFocus()
        web.loadUrl(toHttps(link))
    }

    /** Android bloquea http sin cifrar, así que se intenta la versión https. */
    private fun toHttps(url: String) = url.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView() = WebView(this).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        userAgent = settings.userAgentString
        // Muchos reproductores van en un iframe de otro dominio y necesitan sus cookies.
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = Browser()
        // Enlaces que el sitio entrega como archivo, aunque la URL no diga .mp4.
        setDownloadListener { url, _, disposition, mimeType, _ ->
            val name = URLUtil.guessFileName(url, disposition, mimeType)
            val isVideo = mimeType.orEmpty().startsWith("video/") ||
                VideoFinder.kindOf(name) == MediaKind.VIDEO
            if (isVideo && url.startsWith("https://")) {
                addVideo(Video(url, refererFor(url), userAgent, name = name))
            } else {
                Toast.makeText(context, "Ese archivo no es un video compatible", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private inner class Browser : WebViewClient() {
        /** Se llama en un hilo de red, nunca en el principal. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (request.isForMainFrame) {
                pageUrl = request.url.toString()
                // Se encola antes que los videos de la página nueva, así no se borran.
                runOnUiThread { resetVideos() }
            }
            inspect(request)
            return null // null = que el WebView cargue la petición normalmente
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            return when (request.url.scheme?.lowercase()) {
                "https" -> false
                "http" -> {
                    // En una redirección no se cambia, para no entrar en un ciclo https -> http.
                    val upgrade = request.isForMainFrame && !request.isRedirect
                    if (upgrade) view.loadUrl(toHttps(url))
                    upgrade
                }
                "about", "blob", "data", "javascript" -> false
                else -> true // intent://, market://, etc.: no salir de la app
            }
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            pageUrl = url
            if (!input.hasFocus()) input.setText(url)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            pageUrl = url
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (message == LOADING) message = NO_VIDEOS
            showStatus()
            findInHtml(url)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) showError("El sitio respondió ${response.statusCode}")
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) showError("No se pudo abrir: ${error.description}")
        }
    }

    /** Revisa una petición de red. Puede llamarse desde cualquier hilo. */
    private fun inspect(request: WebResourceRequest) {
        val url = request.url.toString().substringBefore('#')
        if (!url.startsWith("https://")) return
        val kind = VideoFinder.kindOf(url) ?: return
        val sent = request.requestHeaders.orEmpty().entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
        val referer = sent ?: if (request.isForMainFrame) null else refererFor(url)
        val video = Video(url, referer, userAgent, kind)
        runOnUiThread { addVideo(video) }
    }

    /** Igual que un navegador: la página completa al mismo sitio, solo el origen a otros. */
    private fun refererFor(url: String): String? {
        val page = Uri.parse(pageUrl)
        if (page.scheme != "https") return null
        return if (page.authority == Uri.parse(url).authority) pageUrl.substringBefore('#')
        else "https://${page.authority}/"
    }

    /** Busca también en el HTML ya cargado, para los videos que aún no se reproducen. */
    private fun findInHtml(url: String) {
        web.evaluateJavascript("document.documentElement.outerHTML.slice(0, $MAX_HTML)") { json ->
            thread {
                val html = runCatching { JSONTokener(json).nextValue() as? String }.getOrNull()
                val found = if (html == null) emptyList() else VideoFinder.find(html, url)
                runOnUiThread {
                    if (pageUrl == url) found.forEach { addVideo(Video(it, refererFor(it), userAgent, requested = false)) }
                }
            }
        }
    }

    private fun resetVideos() {
        adapter.clear()
        message = LOADING
        showStatus()
    }

    private fun addVideo(video: Video) {
        if (isDestroyed) return
        val index = (0 until adapter.count).firstOrNull { adapter.getItem(it)?.url == video.url }
        if (index == null) {
            adapter.add(video)
        } else {
            // Si ya estaba por el HTML, la petición real trae el Referer exacto y lo reemplaza.
            val old = adapter.getItem(index) ?: return
            if (old.requested || !video.requested) return
            adapter.remove(old)
            adapter.insert(video, index)
        }
        showStatus()
    }

    private fun showError(text: String) {
        message = text
        showStatus()
    }

    private fun showStatus() {
        val count = adapter.count
        list.visibility = if (count == 0) View.GONE else View.VISIBLE
        status.text = if (count == 0) message else "Detectados: $count · toca uno para descargarlo"
    }

    private fun onVideoTapped(position: Int) {
        val video = adapter.getItem(position) ?: return
        if (video.kind == MediaKind.STREAM) {
            Toast.makeText(this, "Streaming, aún no soportado", Toast.LENGTH_SHORT).show()
        } else {
            video.download(this)
        }
    }

    /** Fila con nombre, sitio y botón "Ver". */
    private inner class VideoAdapter : ArrayAdapter<Video>(this@MainActivity, 0) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? VideoRow ?: VideoRow()
            getItem(position)?.let { row.show(it) }
            return row
        }
    }

    private inner class VideoRow : LinearLayout(this@MainActivity) {
        private val label = TextView(context)
        private val preview = Button(context).apply {
            text = "Ver"
            isFocusable = false // si no, el botón impide tocar la fila
        }

        init {
            val pad = (12 * resources.displayMetrics.density).toInt()
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            minimumHeight = pad * 4
            addView(label, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(preview)
        }

        fun show(video: Video) {
            val stream = video.kind == MediaKind.STREAM
            val origin = if (video.requested) "pedido por la página" else "del HTML, dale play para confirmarlo"
            val detail = if (stream) "Streaming, aún no soportado" else "${Uri.parse(video.url).host} · $origin"
            label.text = "${video.name}\n$detail"
            preview.visibility = if (stream) View.GONE else View.VISIBLE
            preview.setOnClickListener { startActivity(PreviewActivity.intent(context, video)) }
        }
    }
}

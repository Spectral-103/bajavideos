package com.luis.bajavideos

import android.annotation.SuppressLint
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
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
import org.json.JSONArray
import org.json.JSONTokener
import kotlin.concurrent.thread

private const val MAX_HTML = 3_000_000
// Los pone cada petición por su cuenta, no se copian de la original.
private val OWN_HEADERS = setOf("range", "if-range", "cookie", "accept-encoding", "user-agent", "referer", "host")
private const val LOADING = "Cargando página..."
private const val NO_IMAGES = "No encontré imágenes grandes en esta página."

/** Portadas primero y luego las imágenes visibles, sin iconos. Devuelve [[url, detalle], ...]. */
private const val FIND_IMAGES = """
(function () {
  var found = [];
  function add(url, detail) {
    try { url = new URL(url, document.baseURI).href; } catch (e) { return; }
    if (url.indexOf('https://') === 0) found.push([url, detail]);
  }
  document.querySelectorAll('video[poster]').forEach(function (v) { add(v.getAttribute('poster'), 'Portada'); });
  document.querySelectorAll('meta[property="og:image"],meta[name="twitter:image"]')
    .forEach(function (m) { if (m.content) add(m.content, 'Portada'); });
  document.querySelectorAll('img').forEach(function (i) {
    if (i.naturalWidth >= 150 && i.naturalHeight >= 150)
      add(i.currentSrc || i.src, i.naturalWidth + 'x' + i.naturalHeight);
  });
  return found.slice(0, 300);
})()
"""
private const val NO_VIDEOS = "Aún no hay videos. Dale play en la página para detectarlos."

class MainActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var web: WebView
    private lateinit var list: ListView
    private lateinit var videos: VideoAdapter
    private lateinit var images: VideoAdapter
    private lateinit var videosTab: Button
    private lateinit var imagesTab: Button
    private var showingImages = false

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
        videos = VideoAdapter()
        images = VideoAdapter()
        videosTab = Button(this).apply { setOnClickListener { selectTab(false) } }
        imagesTab = Button(this).apply {
            setOnClickListener {
                selectTab(true)
                findImages() // vuelve a buscar: muchas cargan al bajar por la página
            }
        }
        list = ListView(this).apply {
            adapter = videos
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
            addView(LinearLayout(context).apply {
                addView(videosTab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(imagesTab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            })
            addView(status)
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        showStatus()
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }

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
            val type = mimeType.orEmpty()
            val kind = when {
                type.startsWith("video/") -> MediaKind.VIDEO
                type.startsWith("image/") -> MediaKind.IMAGE
                else -> VideoFinder.kindOf(name)
            }
            if (kind != null && url.startsWith("https://")) {
                addVideo(Video(url, refererFor(url), userAgent, kind, name, detail = "Archivo"))
            } else {
                Toast.makeText(context, "Ese archivo no es un video ni una imagen", Toast.LENGTH_SHORT).show()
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
            findImages()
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
        if (request.method != "GET") return
        val headers = request.requestHeaders.orEmpty()
        // El reproductor pide por rangos: así se reconocen videos sin extensión en el enlace.
        val hidden = headers.keys.any { it.equals("Range", ignoreCase = true) } && VideoFinder.mayHideVideo(url)
        val kind = VideoFinder.kindOf(url) ?: if (hidden) MediaKind.VIDEO else return
        if (kind == MediaKind.IMAGE) return // las imágenes se buscan en la página, para no listar iconos
        val sent = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
        val referer = sent ?: if (request.isForMainFrame) null else refererFor(url)
        val extra = HashMap(headers.filterKeys { it.lowercase() !in OWN_HEADERS })
        val video = Video(url, referer, userAgent, kind, extraHeaders = extra)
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
                    if (pageUrl == url) found.forEach {
                        val kind = VideoFinder.kindOf(it) ?: MediaKind.VIDEO
                        addVideo(Video(it, refererFor(it), userAgent, kind, requested = false))
                    }
                }
            }
        }
    }

    private fun findImages() {
        val page = pageUrl
        web.evaluateJavascript(FIND_IMAGES) { json ->
            if (isDestroyed || pageUrl != page) return@evaluateJavascript
            val found = runCatching { JSONArray(json) }.getOrNull() ?: return@evaluateJavascript
            for (i in 0 until found.length()) {
                val item = found.getJSONArray(i)
                val url = item.getString(0).substringBefore('#')
                addVideo(Video(url, refererFor(url), userAgent, MediaKind.IMAGE, detail = item.getString(1)))
            }
        }
    }

    private fun selectTab(forImages: Boolean) {
        showingImages = forImages
        list.adapter = if (forImages) images else videos
        showStatus()
    }

    private fun resetVideos() {
        videos.clear()
        images.clear()
        message = LOADING
        showStatus()
    }

    private fun addVideo(detected: Video) {
        if (isDestroyed) return
        val video = if (detected.name != null) detected
        else detected.copy(name = VideoFinder.nameFromTitle(web.title))
        val adapter = if (video.kind == MediaKind.IMAGE) images else videos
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
        videosTab.text = "Videos (${videos.count})"
        imagesTab.text = "Imágenes (${images.count})"
        videosTab.isSelected = !showingImages
        imagesTab.isSelected = showingImages
        videosTab.alpha = if (showingImages) 0.5f else 1f
        imagesTab.alpha = if (showingImages) 1f else 0.5f
        val empty = (if (showingImages) images else videos).count == 0
        list.visibility = if (empty) View.GONE else View.VISIBLE
        status.text = when {
            !empty -> "Toca uno para descargarlo, o Ver para revisarlo antes"
            showingImages && message == NO_VIDEOS -> NO_IMAGES
            else -> message
        }
    }

    private fun onVideoTapped(position: Int) {
        val video = (if (showingImages) images else videos).getItem(position) ?: return
        if (video.kind == MediaKind.DASH) {
            Toast.makeText(this, "Streaming DASH, aún no soportado", Toast.LENGTH_SHORT).show()
        } else {
            DownloadService.start(this, video)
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
            val dash = video.kind == MediaKind.DASH
            val host = Uri.parse(video.url).host
            val origin = if (video.requested) "pedido por la página" else "del HTML, dale play para confirmarlo"
            val detail = when (video.kind) {
                MediaKind.VIDEO -> "$host · $origin"
                MediaKind.HLS -> "Streaming · $host · $origin"
                MediaKind.DASH -> "Streaming DASH, aún no soportado"
                MediaKind.IMAGE -> "${video.detail} · $host"
            }
            label.text = "${video.name}\n$detail"
            preview.visibility = if (dash) View.GONE else View.VISIBLE
            preview.setOnClickListener { startActivity(PreviewActivity.intent(context, video)) }
        }
    }
}

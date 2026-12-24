package com.luis.bajavideos

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

private const val READY = "listo:"
private const val FAILED = "error:"

/**
 * Muestra un video o imagen detectado para comprobar que es el correcto antes de bajarlo.
 * Usa un WebView para pedirlo con el mismo motor, cookies y Referer que la página.
 */
class PreviewActivity : Activity() {
    private lateinit var info: TextView
    private var web: WebView? = null
    private var networkError: String? = null
    private var image = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        val video = intent.getSerializableExtra(VIDEO) as? Video
        if (video == null) {
            finish()
            return
        }

        image = video.kind == MediaKind.IMAGE

        info = TextView(this).apply { text = "Cargando..." }
        val player = createPlayer(video)
        web = player
        val buttons = LinearLayout(this).apply {
            addView(Button(context).apply {
                text = "Cerrar"
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Button(context).apply {
                text = "Descargar"
                setOnClickListener {
                    DownloadService.start(context, video)
                    finish() // deja de pedir el video: algunos sitios limitan las conexiones
                }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        val pad = (12 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply { text = video.name })
            addView(info)
            addView(player, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(buttons)
        }
        // El margen de las barras del sistema va aparte para no perder el padding.
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        })

        player.loadDataWithBaseURL(video.referer, playerHtml(video), "text/html", "utf-8", null)
    }

    override fun onResume() {
        super.onResume()
        web?.onResume()
    }

    override fun onPause() {
        web?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        web?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        web = null
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createPlayer(video: Video) = WebView(this).apply {
        setBackgroundColor(Color.BLACK)
        settings.javaScriptEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.userAgentString = video.userAgent
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webChromeClient = object : WebChromeClient() {
            // La página del reproductor avisa su estado cambiando el título.
            override fun onReceivedTitle(view: WebView, title: String?) {
                when {
                    title == null -> return
                    title.startsWith(READY) -> info.text = title.removePrefix(READY)
                    title.startsWith(FAILED) -> showError(title.removePrefix(FAILED))
                }
            }
        }
        webViewClient = object : WebViewClient() {
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (request.url.lastPathSegment == "favicon.ico") return
                networkError = "el servidor respondió ${response.statusCode}"
                showError("")
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.url.lastPathSegment == "favicon.ico") return
                networkError = error.description.toString()
                showError("")
            }
        }
    }

    /** El error de red es más preciso que el del reproductor, así que tiene prioridad. */
    private fun showError(playerError: String) {
        val advice = if (image) "" else
            "\nRegresa, dale play al video en la página y prueba el que diga \"pedido por la página\"."
        info.text = "No se pudo mostrar: ${networkError ?: playerError}.$advice"
    }

    private fun playerHtml(video: Video): String {
        // "unsafe-url" manda el Referer guardado tal cual, sin recortarlo.
        val policy = if (video.referer == null) "no-referrer" else "unsafe-url"
        // JSONObject.quote también escapa "</", así la URL no puede cerrar el script.
        val source = JSONObject.quote(video.url)
        if (video.kind == MediaKind.IMAGE) return """
            <!DOCTYPE html><html><head>
            <meta name="referrer" content="$policy">
            <meta name="viewport" content="width=device-width">
            <style>html,body{margin:0;height:100%;background:#000}img{width:100%;height:100%;object-fit:contain}</style>
            </head><body><img id="i">
            <script>
            var i = document.getElementById('i');
            i.onload = function () { document.title = '$READY' + i.naturalWidth + 'x' + i.naturalHeight; };
            i.onerror = function () { document.title = '$FAILED' + 'enlace no válido'; };
            i.src = $source;
            </script></body></html>
        """.trimIndent()
        return """
            <!DOCTYPE html><html><head>
            <meta name="referrer" content="$policy">
            <meta name="viewport" content="width=device-width">
            <style>html,body{margin:0;height:100%;background:#000}video{width:100%;height:100%}</style>
            </head><body>
            <video id="v" controls autoplay playsinline controlslist="nofullscreen nodownload"></video>
            <script>
            var v = document.getElementById('v');
            v.onloadedmetadata = function () {
              var t = Math.floor(v.duration), s = t % 60;
              var size = v.videoWidth + 'x' + v.videoHeight;
              document.title = '$READY' + size +
                (isFinite(t) ? ' · ' + Math.floor(t / 60) + ':' + (s < 10 ? '0' : '') + s : '');
            };
            v.onerror = function () {
              var names = {2: 'se cortó la conexión', 3: 'el video está dañado', 4: 'enlace no válido o formato no compatible'};
              document.title = '$FAILED' + (names[v.error.code] || 'error desconocido');
            };
            v.src = $source;
            </script></body></html>
        """.trimIndent()
    }

    companion object {
        private const val VIDEO = "video"

        fun intent(context: Context, video: Video): Intent =
            Intent(context, PreviewActivity::class.java).putExtra(VIDEO, video)
    }
}

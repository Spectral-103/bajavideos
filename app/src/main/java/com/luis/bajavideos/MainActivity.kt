package com.luis.bajavideos

import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

private const val AGENT = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
private const val MAX_HTML = 3_000_000

class MainActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var search: Button
    private lateinit var adapter: ArrayAdapter<String>
    private val videos = mutableListOf<String>()
    private var pageUrl = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        input = EditText(this).apply {
            hint = "Pega el enlace aquí"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        search = Button(this).apply {
            text = "Buscar videos"
            setOnClickListener { searchVideos() }
        }
        status = TextView(this)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1)
        val list = ListView(this).apply {
            this.adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, position, _ -> download(videos[position]) }
        }

        val pad = (16 * resources.displayMetrics.density).toInt()
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            val content = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                addView(input)
                addView(search)
                addView(status)
                addView(list)
            }
            addView(content)
        })

        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        input.setText(VideoFinder.firstLink(shared) ?: shared)
        searchVideos()
    }

    private fun searchVideos() {
        if (!search.isEnabled) return
        val url = VideoFinder.firstLink(input.text.toString().trim())
        if (url == null || !url.startsWith("https://")) {
            status.text = "Escribe un enlace que empiece con https://"
            return
        }
        videos.clear()
        adapter.clear()
        status.text = "Buscando..."
        search.isEnabled = false

        thread {
            val result = runCatching { load(url) }
            runOnUiThread {
                search.isEnabled = true
                result.onSuccess { (finalUrl, found) ->
                    pageUrl = finalUrl
                    videos.addAll(found)
                    adapter.addAll(found.map { VideoFinder.fileName(it) })
                    status.text =
                        if (found.isEmpty()) "No encontré videos MP4/WebM en esa página"
                        else "Toca un video para descargarlo"
                }.onFailure { status.text = "No se pudo abrir: ${it.message}" }
            }
        }
    }

    /** Devuelve la URL final y los videos encontrados. Se llama fuera del hilo principal. */
    private fun load(url: String): Pair<String, List<String>> {
        if (VideoFinder.isDirectVideo(url)) return url to listOf(url)
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", AGENT)
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        try {
            val code = connection.responseCode
            check(code in 200..299) { "el sitio respondió $code" }
            val finalUrl = connection.url.toString()
            val type = connection.contentType.orEmpty()
            if (type.startsWith("video/")) return finalUrl to listOf(finalUrl)

            val html = StringBuilder()
            connection.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(8192)
                while (html.length < MAX_HTML) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    html.append(buffer, 0, read)
                }
            }
            return finalUrl to VideoFinder.find(html.toString(), finalUrl)
        } finally {
            connection.disconnect()
        }
    }

    private fun download(url: String) {
        val name = VideoFinder.fileName(url)
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(name)
            .addRequestHeader("User-Agent", AGENT)
            .addRequestHeader("Referer", pageUrl)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        getSystemService(DownloadManager::class.java).enqueue(request)
        Toast.makeText(this, "Descargando en la carpeta Descargas", Toast.LENGTH_SHORT).show()
    }
}

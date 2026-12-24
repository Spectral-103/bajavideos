package com.luis.bajavideos

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.VideoView

/** Reproduce un video detectado para comprobar que es el correcto antes de bajarlo. */
class PreviewActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(URL)
        val userAgent = intent.getStringExtra(USER_AGENT)
        val name = intent.getStringExtra(NAME)
        if (url == null || userAgent == null || name == null) {
            finish()
            return
        }
        val video = Video(url, intent.getStringExtra(REFERER), userAgent, name = name)

        val info = TextView(this).apply { text = "Cargando video..." }
        val progress = ProgressBar(this)
        val player = VideoView(this)
        val stage = FrameLayout(this).apply {
            addView(player, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            addView(progress, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        }
        val buttons = LinearLayout(this).apply {
            addView(Button(context).apply {
                text = "Cerrar"
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Button(context).apply {
                text = "Descargar"
                setOnClickListener { video.download(context) }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        val pad = (12 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply { text = name })
            addView(info)
            addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(buttons)
        }
        // El margen de las barras del sistema va aparte para no perder el padding.
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        })

        player.setMediaController(MediaController(this).apply { setAnchorView(player) })
        player.setOnPreparedListener { media ->
            progress.visibility = View.GONE
            val size = "${media.videoWidth}x${media.videoHeight}"
            val duration = media.duration
            info.text =
                if (duration > 0) "$size · ${DateUtils.formatElapsedTime(duration / 1000L)}" else size
            player.start()
        }
        player.setOnErrorListener { _, _, _ ->
            progress.visibility = View.GONE
            info.text = "No se pudo reproducir aquí. El enlace pudo caducar o el formato no es compatible."
            true
        }
        player.setVideoURI(Uri.parse(video.url), video.headers())
    }

    companion object {
        private const val URL = "url"
        private const val REFERER = "referer"
        private const val USER_AGENT = "userAgent"
        private const val NAME = "name"

        fun intent(context: Context, video: Video): Intent =
            Intent(context, PreviewActivity::class.java)
                .putExtra(URL, video.url)
                .putExtra(REFERER, video.referer)
                .putExtra(USER_AGENT, video.userAgent)
                .putExtra(NAME, video.name)
    }
}

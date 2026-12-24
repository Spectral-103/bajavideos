package com.luis.bajavideos

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import android.widget.Toast

/** Un video detectado, con los datos de la sesión del WebView que lo pidió. */
data class Video(
    val url: String,
    val referer: String?,
    val userAgent: String,
    val kind: MediaKind = MediaKind.VIDEO,
    val name: String = VideoFinder.fileName(url),
    /** true si la página lo pidió por red; false si solo aparece escrito en el HTML. */
    val requested: Boolean = true,
) {
    /** Los mismos encabezados que mandó el WebView. Las cookies se leen al momento de usarlas. */
    fun headers(): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        referer?.let { put("Referer", it) }
        CookieManager.getInstance().getCookie(url)?.let { put("Cookie", it) }
    }

    fun download(context: Context) {
        val result = runCatching {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            headers().forEach { (key, value) -> request.addRequestHeader(key, value) }
            context.getSystemService(DownloadManager::class.java).enqueue(request)
        }
        val message = result.fold(
            { "Descargando en la carpeta Descargas" },
            { "No se pudo descargar: ${it.message}" },
        )
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}

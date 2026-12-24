package com.luis.bajavideos

import android.webkit.CookieManager
import java.io.Serializable

/** Un video o imagen detectado, con los datos de la sesión del WebView que lo pidió. */
data class Video(
    val url: String,
    val referer: String?,
    val userAgent: String,
    val kind: MediaKind = MediaKind.VIDEO,
    /** null = la URL no trae un nombre útil; se usa el título de la página. */
    val name: String? = VideoFinder.fileName(url),
    /** true si la página lo pidió por red; false si solo aparece escrito en el HTML. */
    val requested: Boolean = true,
    /** Solo para imágenes: "Portada" o su tamaño. */
    val detail: String = "",
    /** Otros encabezados que mandó el WebView al pedirlo. */
    val extraHeaders: HashMap<String, String> = hashMapOf("Accept" to "*/*"),
) : Serializable {

    /** Encabezados para pedir una URL de este video. Cada sitio recibe solo sus cookies. */
    fun headersFor(target: String): Map<String, String> = buildMap {
        putAll(extraHeaders)
        put("User-Agent", userAgent)
        referer?.let { put("Referer", it) }
        CookieManager.getInstance().getCookie(target)?.let { put("Cookie", it) }
    }
}

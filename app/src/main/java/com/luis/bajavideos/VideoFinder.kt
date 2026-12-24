package com.luis.bajavideos

import java.net.URI

enum class MediaKind { VIDEO, STREAM }

/** Reconoce enlaces de video en peticiones de red, en HTML y en textos compartidos. */
object VideoFinder {
    // Algunos sitios terminan el enlace con diagonal: /get_file/123.mp4/
    private val videoExt = Regex("""\.(mp4|webm)/?$""", RegexOption.IGNORE_CASE)
    private val streamExt = Regex("""\.(m3u8|mpd)/?$""", RegexOption.IGNORE_CASE)
    private val quoted = Regex("""["']([^"'<>\s]+?\.(?:mp4|webm)/?(?:\?[^"'<>\s]*)?)["']""", RegexOption.IGNORE_CASE)
    private val link = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    /** Saca el primer enlace de un texto compartido ("Mira esto https://..."). */
    fun firstLink(text: String): String? = link.find(text)?.value

    /** Dice si la URL es un video directo, un streaming o ninguno (null). */
    fun kindOf(url: String): MediaKind? {
        val path = pathOf(url)
        return when {
            videoExt.containsMatchIn(path) -> MediaKind.VIDEO
            streamExt.containsMatchIn(path) -> MediaKind.STREAM
            else -> null
        }
    }

    fun find(html: String, pageUrl: String): List<String> {
        val base = runCatching { URI(pageUrl) }.getOrNull() ?: return emptyList()
        // Algunos sitios guardan las URLs dentro de JSON: https:\/\/...
        val clean = html.replace("\\/", "/").replace("&amp;", "&")
        return quoted.findAll(clean)
            .map { it.groupValues[1] }
            // "function/0/https://..." y similares no son enlaces reales: el sitio los cambia al dar play.
            .filter { it.startsWith("http", ignoreCase = true) || "://" !in it.substringBefore('?') }
            .mapNotNull { runCatching { base.resolve(it).toString() }.getOrNull() }
            .filter { it.startsWith("https://") }
            .distinct()
            .toList()
    }

    fun fileName(url: String): String {
        val last = pathOf(url).trimEnd('/').substringAfterLast('/')
        val safe = last.replace(Regex("""[^A-Za-z0-9._-]"""), "_").takeLast(80)
        return if (kindOf(safe) != null) safe else "video.mp4"
    }

    private fun pathOf(url: String) = url.substringBefore('#').substringBefore('?')
}

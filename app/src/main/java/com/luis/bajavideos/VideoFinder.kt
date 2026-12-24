package com.luis.bajavideos

import java.net.URL

enum class MediaKind { VIDEO, HLS, DASH, IMAGE }

/** Reconoce enlaces de video en peticiones de red, en HTML y en textos compartidos. */
object VideoFinder {
    private const val VIDEO = "mp4|webm|m4v|mov|mkv|avi|3gp|flv|ogv|mpg|mpeg|wmv"

    // Algunos sitios terminan el enlace con diagonal: /get_file/123.mp4/
    private val videoExt = Regex("""\.($VIDEO)/?$""", RegexOption.IGNORE_CASE)
    private val imageExt = Regex("""\.(jpe?g|png|webp|gif|avif|bmp)/?$""", RegexOption.IGNORE_CASE)
    private val anyExt = Regex("""\.[a-z0-9]{1,5}/?$""", RegexOption.IGNORE_CASE)
    private val scriptExt = Regex("""\.(php|aspx?|jsp|bin)/?$""", RegexOption.IGNORE_CASE)
    private val quoted = Regex(
        """["']([^"'<>\s]+?\.(?:$VIDEO|m3u8|mpd)/?(?:\?[^"'<>\s]*)?)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val link = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    /** Saca el primer enlace de un texto compartido ("Mira esto https://..."). */
    fun firstLink(text: String): String? = link.find(text)?.value

    /** Dice qué tipo de video o imagen es la URL según su extensión, o null si no lo parece. */
    fun kindOf(url: String): MediaKind? {
        val path = pathOf(url).trimEnd('/').lowercase()
        return when {
            path.endsWith(".m3u8") -> MediaKind.HLS
            path.endsWith(".mpd") -> MediaKind.DASH
            videoExt.containsMatchIn(path) -> MediaKind.VIDEO
            imageExt.containsMatchIn(path) -> MediaKind.IMAGE
            else -> null
        }
    }

    /** Enlaces sin extensión reconocible (/video/123, get.php): pueden ser video si se piden por rangos. */
    fun mayHideVideo(url: String): Boolean {
        val last = lastSegment(url)
        return !anyExt.containsMatchIn(last) || scriptExt.containsMatchIn(last)
    }

    fun find(html: String, pageUrl: String): List<String> {
        // Algunos sitios guardan las URLs dentro de JSON: https:\/\/...
        val clean = html.replace("\\/", "/").replace("&amp;", "&")
        return quoted.findAll(clean)
            .map { it.groupValues[1] }
            // "function/0/https://..." y similares no son enlaces reales: el sitio los cambia al dar play.
            .filter { it.startsWith("http", ignoreCase = true) || "://" !in it.substringBefore('?') }
            .mapNotNull { runCatching { URL(URL(pageUrl), it).toString() }.getOrNull() }
            .filter { it.startsWith("https://") }
            .distinct()
            .toList()
    }

    /** Nombre del archivo según la URL, o null si la URL no dice nada útil. */
    fun fileName(url: String): String? {
        if (kindOf(url) != MediaKind.VIDEO && kindOf(url) != MediaKind.IMAGE) return null
        return lastSegment(url).replace(Regex("""[^A-Za-z0-9._-]"""), "_").takeLast(80)
    }

    /** Convierte el título de una página en un nombre de archivo sin extensión. */
    fun nameFromTitle(title: String?): String =
        title.orEmpty()
            .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '.')
            .take(80)
            .trim()
            .ifEmpty { "video" }

    private fun lastSegment(url: String) = pathOf(url).trimEnd('/').substringAfterLast('/')

    private fun pathOf(url: String) = url.substringBefore('#').substringBefore('?')
}

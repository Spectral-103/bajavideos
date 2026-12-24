package com.luis.bajavideos

import java.net.URI

/** Busca enlaces directos a videos MP4/WebM dentro del HTML de una página. */
object VideoFinder {
    private val videoExt = Regex("""\.(mp4|webm)$""", RegexOption.IGNORE_CASE)
    private val quoted = Regex("""["']([^"'<>\s]+?\.(?:mp4|webm)(?:\?[^"'<>\s]*)?)["']""", RegexOption.IGNORE_CASE)
    private val link = Regex("""https?://[^\s"'<>]+""")

    /** Saca el primer enlace de un texto compartido ("Mira esto https://..."). */
    fun firstLink(text: String): String? = link.find(text)?.value

    fun isDirectVideo(url: String): Boolean =
        videoExt.containsMatchIn(url.substringBefore('?').substringBefore('#'))

    fun find(html: String, pageUrl: String): List<String> {
        val base = URI(pageUrl)
        // Algunos sitios guardan las URLs dentro de JSON: https:\/\/...
        val clean = html.replace("\\/", "/").replace("&amp;", "&")
        return quoted.findAll(clean)
            .mapNotNull { runCatching { base.resolve(it.groupValues[1]).toString() }.getOrNull() }
            .filter { it.startsWith("https://") }
            .distinct()
            .toList()
    }

    fun fileName(url: String): String {
        val last = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val safe = last.replace(Regex("""[^A-Za-z0-9._-]"""), "_").takeLast(80)
        return if (isDirectVideo(safe)) safe else "video.mp4"
    }
}

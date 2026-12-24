package com.luis.bajavideos

import java.net.URL

/** Pedazo de un video HLS. Si length no es null, es solo un rango de bytes de la URL. */
data class Segment(val url: String, val offset: Long = 0, val length: Long? = null) {
    val range: String? get() = length?.let { "bytes=$offset-${offset + it - 1}" }
}

/** Lista .m3u8 ya interpretada. */
sealed class Playlist {
    /** Varias calidades: hay que abrir la lista de la elegida. */
    data class Master(val bestUrl: String) : Playlist()

    /** Los pedazos en orden. fragmentedMp4 = al unirlos queda un .mp4; si no, un .ts. */
    data class Media(val segments: List<Segment>, val fragmentedMp4: Boolean) : Playlist()
}

object Hls {
    private val attribute = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    fun parse(text: String, baseUrl: String): Playlist {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.firstOrNull()?.removePrefix("\uFEFF")?.startsWith("#EXTM3U") != true) {
            throw UnsupportedVideo("la lista de streaming no es válida")
        }
        return if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) master(lines, baseUrl)
        else media(lines, baseUrl)
    }

    private fun master(lines: List<String>, baseUrl: String): Playlist {
        val separateAudio = lines.filter { it.startsWith("#EXT-X-MEDIA:") }
            .map { attributes(it) }
            .filter { it["TYPE"] == "AUDIO" && it["URI"] != null }
            .mapNotNull { it["GROUP-ID"] }
            .toSet()
        val variants = lines.withIndex()
            .filter { it.value.startsWith("#EXT-X-STREAM-INF") }
            .mapNotNull { (index, line) ->
                val uri = lines.drop(index + 1).firstOrNull { !it.startsWith("#") }
                uri?.let { attributes(line) to it }
            }
        val best = variants.filter { (info, _) -> info["AUDIO"] !in separateAudio }
            .maxByOrNull { (info, _) -> info["BANDWIDTH"]?.toLongOrNull() ?: 0 }
            ?: throw UnsupportedVideo("este streaming trae el audio por separado, aún no soportado")
        return Playlist.Master(resolve(baseUrl, best.second))
    }

    private fun media(lines: List<String>, baseUrl: String): Playlist {
        if ("#EXT-X-ENDLIST" !in lines) throw UnsupportedVideo("es una transmisión en vivo, aún no soportada")
        val segments = mutableListOf<Segment>()
        var map: Segment? = null
        var range: String? = null
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-KEY") ->
                    if (attributes(line)["METHOD"] != "NONE") throw UnsupportedVideo("el video está cifrado, no se puede descargar")
                line.startsWith("#EXT-X-MAP") -> {
                    val info = attributes(line)
                    val uri = info["URI"] ?: throw UnsupportedVideo("la lista de streaming no es válida")
                    val next = segment(resolve(baseUrl, uri), info["BYTERANGE"], null)
                    if (next != map) segments += next
                    map = next
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> range = line.substringAfter(':')
                !line.startsWith("#") -> {
                    segments += segment(resolve(baseUrl, line), range, segments.lastOrNull())
                    range = null
                }
            }
        }
        if (segments.isEmpty()) throw UnsupportedVideo("la lista de streaming está vacía")
        return Playlist.Media(segments, fragmentedMp4 = map != null)
    }

    /** El rango es "largo@inicio"; sin inicio, sigue donde acabó el pedazo anterior. */
    private fun segment(url: String, range: String?, previous: Segment?): Segment {
        val length = range?.substringBefore('@')?.trim()?.toLongOrNull() ?: return Segment(url)
        val offset = range.substringAfter('@', "").trim().toLongOrNull()
            ?: previous?.takeIf { it.url == url }?.let { it.offset + (it.length ?: 0) }
            ?: 0
        return Segment(url, offset, length)
    }

    private fun attributes(line: String): Map<String, String> =
        attribute.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }

    private fun resolve(baseUrl: String, uri: String) = URL(URL(baseUrl), uri).toString()
}

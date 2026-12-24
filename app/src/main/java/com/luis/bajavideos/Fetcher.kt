package com.luis.bajavideos

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException

class HttpError(val code: Int) : IOException("el servidor respondió $code")

/** Error que no se arregla reintentando. */
class UnsupportedVideo(message: String) : IOException(message)

/** Descarga archivos y streaming HLS. No depende de Android, para poder probarlo en una PC. */
class Fetcher(
    private val connect: (URL) -> HttpURLConnection,
    private val headersFor: (String) -> Map<String, String>,
    private val saveCookies: (String, List<String>) -> Unit,
    private val isCancelled: () -> Boolean,
    private val onProgress: (done: Long, total: Long) -> Unit,
    private val retryDelayMs: Long = 2_000,
) {
    /** openOutput recibe el Content-Type de la respuesta y crea el archivo. */
    fun file(url: String, openOutput: (contentType: String) -> FileChannel) {
        var output: FileChannel? = null
        var done = 0L
        var failures = 0
        var restarts = 0
        var useRange = true
        try {
            while (true) {
                val before = done
                try {
                    val connection = open(url, if (useRange) "bytes=$done-" else null)
                    try {
                        rejectPage(connection)
                        val out = output ?: openOutput(connection.contentType.orEmpty()).also { output = it }
                        val partial = connection.responseCode == 206
                        if (!partial && done > 0) {
                            // El servidor no sabe reanudar: hay que empezar de nuevo.
                            if (++restarts > MAX_FAILURES) throw UnsupportedVideo("la conexión se corta y el servidor no permite reanudar")
                            done = 0
                            out.truncate(0)
                        }
                        val total = if (partial) totalOf(connection) else connection.contentLengthLong
                        connection.inputStream.use { input ->
                            copy(input, out) { done += it; onProgress(done, total) }
                        }
                        if (total < 0 || done >= total) return
                    } finally {
                        connection.disconnect()
                    }
                } catch (e: IOException) {
                    if (e is HttpError && e.code == 416 && done == 0L && useRange) {
                        useRange = false
                        continue
                    }
                    if (done > before) failures = 0
                    if (isPermanent(e, failures)) throw e
                    failures++
                    pause(failures)
                    continue
                }
                // Algunos servidores mandan el archivo en partes: se pide la siguiente.
                if (done > before) failures = 0
                else if (++failures >= MAX_FAILURES) throw IOException("la conexión se cortó")
            }
        } finally {
            output?.close()
        }
    }

    /** openOutput recibe si el resultado es .mp4 (true) o .ts (false) y crea el archivo. */
    fun hls(url: String, openOutput: (mp4: Boolean) -> FileChannel) {
        var playlist = playlist(url)
        if (playlist is Playlist.Master) playlist = playlist(playlist.bestUrl)
        val media = playlist as? Playlist.Media ?: throw UnsupportedVideo("la lista de streaming no es válida")
        openOutput(media.fragmentedMp4).use { out ->
            media.segments.forEachIndexed { index, segment ->
                val start = out.position()
                retry {
                    out.truncate(start) // borra lo que haya quedado de un intento fallido
                    val connection = open(segment.url, segment.range)
                    try {
                        rejectPage(connection)
                        if (segment.length != null && connection.responseCode != 206) {
                            throw UnsupportedVideo("el servidor no permite descargar por partes")
                        }
                        val expected = connection.contentLengthLong
                        connection.inputStream.use { copy(it, out) {} }
                        if (expected >= 0 && out.position() - start < expected) throw IOException("la conexión se cortó")
                    } finally {
                        connection.disconnect()
                    }
                }
                onProgress(index + 1L, media.segments.size.toLong())
            }
        }
    }

    private fun playlist(url: String): Playlist = retry {
        val connection = open(url, null)
        try {
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            Hls.parse(text, connection.url.toString())
        } finally {
            connection.disconnect()
        }
    }

    /** Sigue las redirecciones a mano para mandar a cada sitio solo sus propias cookies. */
    private fun open(startUrl: String, range: String?): HttpURLConnection {
        var url = startUrl
        repeat(MAX_REDIRECTS) {
            checkCancelled()
            val connection = connect(URL(url))
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 20_000
            connection.readTimeout = 30_000
            headersFor(url).forEach { (key, value) -> connection.setRequestProperty(key, value) }
            // Sin compresión, para que los tamaños y rangos coincidan.
            connection.setRequestProperty("Accept-Encoding", "identity")
            range?.let { connection.setRequestProperty("Range", it) }
            try {
                val code = connection.responseCode
                connection.headerFields.entries
                    .firstOrNull { it.key.equals("Set-Cookie", ignoreCase = true) }
                    ?.let { saveCookies(url, it.value) }
                if (code == 200 || code == 206) return connection
                val location = connection.getHeaderField("Location")
                if (code !in REDIRECTS || location == null) throw HttpError(code)
                url = URL(URL(url), location).toString()
            } catch (e: IOException) {
                connection.disconnect()
                throw e
            }
            connection.disconnect()
        }
        throw IOException("demasiadas redirecciones")
    }

    private fun rejectPage(connection: HttpURLConnection) {
        if (connection.contentType.orEmpty().startsWith("text/html", ignoreCase = true)) {
            throw UnsupportedVideo("el servidor mandó una página en vez del archivo")
        }
    }

    private fun totalOf(connection: HttpURLConnection): Long =
        connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1

    private fun copy(input: InputStream, out: FileChannel, onRead: (Int) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            checkCancelled()
            val read = input.read(buffer)
            if (read < 0) return
            val bytes = ByteBuffer.wrap(buffer, 0, read)
            while (bytes.hasRemaining()) out.write(bytes)
            onRead(read)
        }
    }

    private fun <T> retry(block: () -> T): T {
        var failures = 0
        while (true) {
            try {
                return block()
            } catch (e: IOException) {
                if (isPermanent(e, failures)) throw e
                failures++
                pause(failures)
            }
        }
    }

    /** El 403 se reintenta una vez: a veces solo significa "demasiadas conexiones a la vez". */
    private fun isPermanent(e: IOException, failures: Int): Boolean = when {
        e is UnsupportedVideo || failures + 1 >= MAX_FAILURES -> true
        e !is HttpError -> false
        e.code == 403 -> failures >= 1
        e.code == 408 || e.code == 429 -> false
        else -> e.code in 400..499
    }

    private fun pause(failures: Int) {
        val until = System.nanoTime() + retryDelayMs * failures * 1_000_000
        while (System.nanoTime() < until) {
            checkCancelled()
            Thread.sleep(100)
        }
    }

    private fun checkCancelled() {
        if (isCancelled()) throw CancellationException()
    }

    private companion object {
        const val MAX_FAILURES = 5
        const val MAX_REDIRECTS = 10
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}

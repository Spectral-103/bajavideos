package com.luis.bajavideos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.http.HttpEngine
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.text.format.Formatter
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.widget.Toast
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Baja los videos e imágenes en segundo plano, con progreso y botón de cancelar en la notificación. */
class DownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2)
    private val cancelFlags = ConcurrentHashMap<Int, AtomicBoolean>()
    private lateinit var notifications: NotificationManager
    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Descargas", NotificationManager.IMPORTANCE_LOW)
        )
        // Si la app se cerró a media descarga, quedan avisos de progreso que ya no avanzan.
        notifications.activeNotifications.filter { it.isOngoing }.forEach { notifications.cancel(it.id) }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BajaVideos:descarga")
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelFlags[intent.getIntExtra(EXTRA_ID, 0)]?.set(true)
            stopIfIdle()
            return START_NOT_STICKY
        }
        startForeground(
            FOREGROUND_ID,
            builder("BajaVideos", "Descargando").build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        @Suppress("DEPRECATION")
        val video = intent?.getSerializableExtra(EXTRA_VIDEO) as? Video
        if (video == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        val id = nextId++
        val cancelled = AtomicBoolean(false)
        cancelFlags[id] = cancelled
        wakeLock.acquire(MAX_WAKE_MS)
        showProgress(id, video, 0, -1)
        pool.execute {
            val job = Job(id, video, cancelled)
            val result = runCatching { job.run() }
            main.post { finish(id, video, job, result.exceptionOrNull()) }
        }
        return START_NOT_STICKY
    }

    /** Android 15 limita el tiempo de este tipo de servicio y exige detenerlo. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelFlags.values.forEach { it.set(true) }
        stopSelf()
    }

    override fun onDestroy() {
        cancelFlags.values.forEach { it.set(true) }
        pool.shutdown()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun stopIfIdle() {
        if (cancelFlags.isNotEmpty()) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun finish(id: Int, video: Video, job: Job, error: Throwable?) {
        cancelFlags.remove(id)
        when (error) {
            null -> {
                val open = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(job.file, job.mimeType)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                val tap = PendingIntent.getActivity(this, id, open, PendingIntent.FLAG_IMMUTABLE)
                notifyResult(id, job.fileName, "Descarga completa. Está en la carpeta Descargas", tap)
            }
            is CancellationException -> notifications.cancel(id)
            else -> notifyResult(id, titleOf(video), "No se pudo descargar: ${error.message ?: error.javaClass.simpleName}", null)
        }
        stopIfIdle()
    }

    private fun notifyResult(id: Int, title: String, text: String, tap: PendingIntent?) {
        val notification = builder(title, text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
        notifications.notify(id, notification)
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun showProgress(id: Int, video: Video, done: Long, total: Long) {
        val text = when {
            done == 0L -> "Conectando..."
            video.kind == MediaKind.HLS -> "Parte $done de $total"
            total > 0 -> "${Formatter.formatFileSize(this, done)} de ${Formatter.formatFileSize(this, total)}"
            else -> Formatter.formatFileSize(this, done)
        }
        val cancel = PendingIntent.getService(
            this, id,
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, id),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val percent = if (total > 0) (done * 100 / total).toInt() else 0
        val notification = builder(titleOf(video), text)
            .setOngoing(true)
            .setProgress(100, percent, total <= 0)
            .addAction(Notification.Action.Builder(null, "Cancelar", cancel).build())
            .build()
        notifications.notify(id, notification)
    }

    private fun builder(title: String, text: String) = Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(title)
        .setContentText(text)
        .setOnlyAlertOnce(true)

    private fun titleOf(video: Video) = video.name ?: "archivo"

    /** Una descarga. run() corre en un hilo del pool. */
    private inner class Job(
        private val id: Int,
        private val video: Video,
        private val cancelled: AtomicBoolean,
    ) {
        var file: Uri? = null
            private set
        var mimeType = "video/*"
            private set
        var fileName = titleOf(video)
            private set
        private var lastUpdate = 0L

        fun run() {
            val fetcher = Fetcher(
                connect = ::connect,
                headersFor = video::headersFor,
                saveCookies = { url, cookies ->
                    cookies.forEach { CookieManager.getInstance().setCookie(url, it) }
                },
                isCancelled = cancelled::get,
                onProgress = ::progress,
            )
            try {
                if (video.kind == MediaKind.HLS) {
                    fetcher.hls(video.url) { mp4 -> create(if (mp4) "mp4" else "ts") }
                } else {
                    fetcher.file(video.url) { type -> create(extensionFor(type)) }
                }
                val uri = file ?: throw IOException("no se creó el archivo")
                val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                contentResolver.update(uri, ready, null, null)
            } catch (e: Throwable) {
                file?.let { contentResolver.delete(it, null, null) } // no dejar archivos a medias
                throw e
            }
        }

        private fun progress(done: Long, total: Long) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdate < 1_000) return
            lastUpdate = now
            showProgress(id, video, done, total)
        }

        private fun extensionFor(contentType: String): String {
            val current = video.name.orEmpty().substringAfterLast('.', "").lowercase()
            val known = current.isNotEmpty() && VideoFinder.kindOf("x.$current") == video.kind
            val type = contentType.substringBefore(';').trim().lowercase()
            val types = MimeTypeMap.getSingleton()
            if (video.kind == MediaKind.IMAGE) {
                // Muchos sitios mandan WebP en un enlace .jpg: manda el formato real.
                if (known && (!type.startsWith("image/") || types.getMimeTypeFromExtension(current) == type)) return current
                return types.getExtensionFromMimeType(type)?.takeIf { type.startsWith("image/") } ?: "jpg"
            }
            if (known) return current
            return types.getExtensionFromMimeType(type)
                ?.takeIf { type.startsWith("video/") || type.startsWith("audio/") } ?: "mp4"
        }

        private fun create(extension: String): FileChannel {
            val title = titleOf(video)
            val base = if (VideoFinder.kindOf(title) != null) title.substringBeforeLast('.') else title
            fileName = "$base.$extension"
            mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase())
                ?: "application/octet-stream"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("no se pudo crear el archivo")
            file = uri
            val stream = contentResolver.openOutputStream(uri, "w") as? FileOutputStream
                ?: throw IOException("no se pudo abrir el archivo")
            return stream.channel
        }
    }

    /** Desde Android 14 usa el motor de red de Chromium, como el WebView; antes, el del sistema. */
    private fun connect(url: URL): HttpURLConnection {
        if (Build.VERSION.SDK_INT >= 34) {
            val connection = runCatching { ChromiumNetwork.open(applicationContext, url) }.getOrNull()
            if (connection != null) return connection
        }
        return url.openConnection() as HttpURLConnection
    }

    companion object {
        private const val CHANNEL = "descargas"
        private const val ACTION_CANCEL = "cancelar"
        private const val EXTRA_ID = "id"
        private const val EXTRA_VIDEO = "video"
        private const val FOREGROUND_ID = 1
        private const val MAX_WAKE_MS = 6 * 60 * 60 * 1000L

        // Distinto en cada arranque, para no pisar avisos de descargas anteriores.
        private var nextId = (System.currentTimeMillis() / 1000 % 1_000_000_000).toInt() + 2

        fun start(context: Context, video: Video) {
            val intent = Intent(context, DownloadService::class.java).putExtra(EXTRA_VIDEO, video)
            context.startForegroundService(intent)
            Toast.makeText(context, "Descargando. Mira el avance en las notificaciones", Toast.LENGTH_SHORT).show()
        }
    }
}

/** Aparte para que Android 13 y anteriores nunca carguen HttpEngine. */
private object ChromiumNetwork {
    private var engine: HttpEngine? = null

    @Synchronized
    fun open(context: Context, url: URL): HttpURLConnection? {
        if (Build.VERSION.SDK_INT < 34) return null
        val current = engine ?: HttpEngine.Builder(context).build().also { engine = it }
        return current.openConnection(url) as? HttpURLConnection
    }
}

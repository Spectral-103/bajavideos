# BajaVideos

App Android para detectar, ver y descargar videos e imágenes. Úsala solo con contenido propio,
con permiso del autor o con licencia que permita descargarlo.

## Obtener el APK con GitHub
1. Crea un repositorio nuevo en GitHub.
2. Sube el contenido de esta carpeta, incluida la carpeta oculta `.github`.
3. Abre la pestaña Actions y espera a que termine "Compilar APK".
4. Descarga el artefacto BajaVideos-apk, descomprímelo e instala el APK en tu teléfono.

También puedes abrir la carpeta con Android Studio y darle Run.

## Cómo se usa
1. Pega un enlace y toca Abrir, o comparte el enlace a BajaVideos desde otra app.
2. Navega en la página y dale play al video.
3. Abajo hay dos listas: Videos e Imágenes (la portada va primero). "Ver" los muestra
   dentro de la app; tocar el nombre los descarga en la carpeta Descargas.

La descarga usa el User-Agent, el Referer y las cookies de la sesión del WebView.

## Límites de esta versión
- Solo https.
- Baja archivos de video (MP4, WebM, MOV, MKV y otros) y streaming HLS (.m3u8), que queda en .ts o .mp4.
- Las imágenes se guardan en su formato original (JPG, PNG, WebP, GIF); no hay conversión.
- No baja HLS en vivo, cifrado o con el audio por separado, ni DASH (.mpd), ni contenido con DRM.

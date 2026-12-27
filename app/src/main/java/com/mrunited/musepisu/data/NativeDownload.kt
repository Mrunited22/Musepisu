package com.mrunited.musepisu.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.mrunited.musepisu.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/**
 * Penulis file unduhan ke folder Download.
 *
 * Android 10+: MediaStore dengan IS_PENDING, file hanya tampil
 * sesudah selesai. Gagal/putus = baris MediaStore dihapus, tidak
 * ada file setengah jadi yang terlihat seperti berhasil.
 * Android lama: tulis ke file .part dulu, rename sesudah selesai.
 */
class DownloadSink private constructor(
    private val context: Context,
    val fileName: String,
    private val mimeType: String,
    private val mediaUri: Uri?,
    private val partFile: File?,
    private val finalFile: File?,
    private val stream: OutputStream
) {
    private var finished = false

    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        stream.write(bytes, offset, length)
    }

    fun finish(): String {
        stream.flush()
        stream.close()
        finished = true
        if (mediaUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            context.contentResolver.update(mediaUri, values, null, null)
        }
        if (partFile != null && finalFile != null) {
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
        }
        return fileName
    }

    fun abort() {
        try { stream.close() } catch (_: Exception) {}
        if (finished) return
        if (mediaUri != null) {
            try { context.contentResolver.delete(mediaUri, null, null) } catch (_: Exception) {}
        }
        try { partFile?.delete() } catch (_: Exception) {}
    }

    companion object {
        fun sanitizeFileName(rawName: String, mimeType: String): String {
            var name = rawName
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("[\\u0000-\\u001F<>:\"/\\\\|?*]"), "_")
                .trim()
                .trim('.')
            if (name.isBlank()) name = "musepisu_file"
            if (!name.contains('.')) {
                val ext = MimeTypeMap.getSingleton()
                    .getExtensionFromMimeType(mimeType.substringBefore(';').trim())
                if (!ext.isNullOrBlank()) name = "$name.$ext"
            }
            if (name.length > 180) {
                val dot = name.lastIndexOf('.')
                name = if (dot > 0) {
                    val ext = name.substring(dot).take(16)
                    name.substring(0, 180 - ext.length) + ext
                } else {
                    name.take(180)
                }
            }
            return name
        }

        fun create(context: Context, rawName: String, mimeType: String): DownloadSink {
            val safeMime = mimeType.substringBefore(';').trim()
                .ifBlank { "application/octet-stream" }
            val safeName = sanitizeFileName(rawName, safeMime)
            val ctx = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, safeMime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: throw IOException("Folder Download tidak bisa dibuka")
                val out = ctx.contentResolver.openOutputStream(uri)
                if (out == null) {
                    try { ctx.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                    throw IOException("Folder Download tidak bisa dibuka")
                }
                return DownloadSink(ctx, safeName, safeMime, uri, null, null, out)
            }

            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            )
            if (!dir.exists()) dir.mkdirs()
            var finalFile = File(dir, safeName)
            if (finalFile.exists()) {
                val dot = safeName.lastIndexOf('.')
                val base = if (dot > 0) safeName.substring(0, dot) else safeName
                val ext = if (dot > 0) safeName.substring(dot) else ""
                var n = 1
                while (finalFile.exists()) {
                    finalFile = File(dir, "$base ($n)$ext")
                    n++
                }
            }
            val part = File(dir, finalFile.name + ".part")
            if (part.exists()) part.delete()
            return DownloadSink(
                ctx,
                finalFile.name,
                safeMime,
                null,
                part,
                finalFile,
                FileOutputStream(part)
            )
        }
    }
}

/**
 * Unduhan URL native streaming lewat rute tunnel yang sudah dipilih.
 * Bukan fetch JavaScript: tidak kena CORS halaman, file besar tidak
 * dimuat utuh ke memori, dan rute dicek ulang selama streaming.
 * Tunnel putus/berubah di tengah = gagal + file parsial dihapus,
 * tidak pernah lanjut direct.
 */
object NativeDownloader {

    fun download(
        context: Context,
        route: NetworkTunnel.DownloadRoute,
        startUrl: String,
        userAgent: String,
        referer: String?,
        guessedName: String,
        guessedMime: String,
        cookieForUrl: (String) -> String?,
        onResponseCookies: (String, List<String>) -> Unit
    ): String {
        var currentUrl = startUrl
        var redirects = 0
        while (true) {
            if (!NetworkTunnel.isDownloadRouteStillValid(context, route)) {
                throw IOException("Tunnel putus, unduhan dibatalkan")
            }
            val url = URL(currentUrl)
            val scheme = url.protocol.lowercase()
            if (scheme != "http" && scheme != "https") {
                throw IOException("Alamat unduhan tidak didukung")
            }
            if (BuildConfig.IS_TUNNEL_ONLY && scheme != "https") {
                throw IOException("Unduhan HTTP diblokir di Musepisu45")
            }
            val conn = (url.openConnection(route.proxy) as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 60_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                if (!referer.isNullOrBlank()) {
                    setRequestProperty("Referer", referer)
                }
                val cookies = cookieForUrl(currentUrl)
                if (!cookies.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookies)
                }
                if (route.proxyAuthorization != null) {
                    if (scheme == "https") {
                        // Header manual pada CONNECT HTTPS tidak
                        // aman/terjamin di HttpURLConnection Android:
                        // gagal jelas, jangan bocorkan kredensial
                        // proxy ke server tujuan.
                        throw IOException(
                            "Proxy HTTP berpassword belum didukung untuk unduhan HTTPS"
                        )
                    }
                    setRequestProperty("Proxy-Authorization", route.proxyAuthorization)
                }
            }
            try {
                val code = conn.responseCode
                val setCookies = conn.headerFields.entries
                    .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                    .flatMap { it.value }
                if (setCookies.isNotEmpty()) {
                    onResponseCookies(currentUrl, setCookies)
                }
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("Server mengalihkan tanpa alamat tujuan")
                    if (++redirects > 10) throw IOException("Terlalu banyak pengalihan")
                    val next = URL(url, location)
                    if (BuildConfig.IS_TUNNEL_ONLY &&
                        url.protocol.equals("https", true) &&
                        !next.protocol.equals("https", true)
                    ) {
                        throw IOException("Pengalihan ke HTTP diblokir di Musepisu45")
                    }
                    currentUrl = next.toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("Server menolak unduhan (HTTP $code)")
                }
                val mime = conn.contentType?.substringBefore(';')?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: guessedMime.ifBlank { "application/octet-stream" }
                val fileName = fileNameFromContentDisposition(
                    conn.getHeaderField("Content-Disposition")
                ) ?: guessedName
                val sink = DownloadSink.create(context, fileName, mime)
                try {
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var lastRouteCheck = System.currentTimeMillis()
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read > 0) sink.write(buffer, 0, read)
                            val now = System.currentTimeMillis()
                            if (now - lastRouteCheck >= 1_000L) {
                                lastRouteCheck = now
                                if (!NetworkTunnel.isDownloadRouteStillValid(context, route)) {
                                    throw IOException("Tunnel putus, unduhan dibatalkan")
                                }
                            }
                        }
                    }
                    if (!NetworkTunnel.isDownloadRouteStillValid(context, route)) {
                        throw IOException("Tunnel putus, unduhan dibatalkan")
                    }
                    return sink.finish()
                } catch (e: Exception) {
                    sink.abort()
                    throw e
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun fileNameFromContentDisposition(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val star = Regex(
            """filename\*\s*=\s*([^;]+)""",
            RegexOption.IGNORE_CASE
        ).find(header)?.groupValues?.getOrNull(1)?.trim()?.trim('"')
        if (!star.isNullOrBlank()) {
            val encoded = star.substringAfter("''", star)
            return try {
                URLDecoder.decode(encoded, Charsets.UTF_8.name())
            } catch (_: Exception) {
                encoded
            }
        }
        val plain = Regex(
            """filename\s*=\s*(?:"([^"]+)"|([^;]+))""",
            RegexOption.IGNORE_CASE
        ).find(header)
        return plain?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: plain?.groupValues?.getOrNull(2)?.trim()?.trim('"')
                ?.takeIf { it.isNotBlank() }
    }
}

package com.github.tvbox.osc.mobile.ext.videodownload

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 每个任务独占一个目录。只有完整文件或所有 HLS 分片落盘后才发布入口文件。 */
internal class DownloadTransfer(
    private val directory: File,
    private val headers: Map<String, String>,
    private val requestedName: String = "video.mp4",
    private val metadata: File = directory,
    private val progress: (DownloadProgress) -> Unit,
) {
    @Volatile private var cancelled = false
    @Volatile private var active: Call? = null
    private var lastUpdate = 0L
    private lateinit var origin: HttpUrl

    fun cancel() {
        cancelled = true
        active?.cancel()
    }

    fun download(url: String): SavedMedia {
        origin = HttpUrl.parse(url) ?: throw DownloadError("仅支持 HTTP 或 HTTPS 点播地址")
        val format = headers.entries.firstOrNull { it.key.equals("TVBox-Format", true) }?.value.orEmpty().lowercase()
        if (format.contains("dash") || origin.encodedPath().endsWith(".mpd", true)) {
            throw DownloadError("暂不支持 DASH 下载")
        }
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw DownloadError("无法创建下载目录，请检查存储空间")
        }
        if (!directory.isDirectory) throw DownloadError("下载目录不可用，请检查存储权限")

        if (!metadata.isDirectory && !metadata.mkdirs() && !metadata.isDirectory) throw DownloadError("无法保存下载记录")
        val partial = File(directory, "video.part")
        val validatorFile = File(metadata, "resume")
        val key = digest(origin.toString())
        val token = validatorFile.takeIf { it.isFile }?.readLines()
            ?.takeIf { it.size == 2 && it[0] == key && partial.length() > 0 }?.last()
        val offset = if (token != null) partial.length() else 0L
        var response = get(origin, offset, token)
        if (offset > 0 && (response.code() == 416 || response.code() == 206 && !validRange(response, offset, token))) {
            response.close()
            response = get(origin)
        }

        var base = response.request().url()
        var lines: List<String>
        response.use {
            checkStatus(it)
            if (it.code() == 206) {
                if (offset == 0L || !validRange(it, offset, token)) throw DownloadError("服务器返回了不完整的文件")
                return saveVideo(it, partial, validatorFile, offset, key)
            }
            val prefix = prefix(it)
            if (!prefix.startsWith("#EXTM3U")) {
                if (format == "hls" || format.contains("mpegurl") || format.contains("m3u8") ||
                    base.encodedPath().endsWith(".m3u8", true) || mime(it).contains("mpegurl")) {
                    throw DownloadError("HLS 播放列表无效")
                }
                validateMedia(it, prefix)
                return saveVideo(it, partial, validatorFile, 0, key)
            }
            lines = playlist(it)
        }

        repeat(4) {
            val variant = OfflineHls.variant(base, lines)
                ?: return saveHls(OfflineHls.media(base, lines))
            get(variant).use {
                checkStatus(it)
                if (it.code() != 200) throw DownloadError("HLS 列表不完整")
                base = it.request().url()
                lines = playlist(it)
            }
        }
        throw DownloadError("HLS 播放列表嵌套过深")
    }

    private fun get(url: HttpUrl, offset: Long = 0, token: String? = null): Response {
        var target = url
        repeat(8) {
            val request = Request.Builder().url(target)
            val sameOrigin = target.scheme() == origin.scheme() && target.host() == origin.host() &&
                target.port() == origin.port()
            headers.forEach { (name, value) ->
                val lower = name.lowercase()
                if (name.isNotBlank() && value.isNotBlank() && lower !in ignoredHeaders &&
                    (sameOrigin || lower in publicHeaders)) request.header(name, value)
            }
            request.header("Accept-Encoding", "identity")
            if (token != null) request.header("Range", "bytes=$offset-").header("If-Range", token)
            val call = client.newCall(request.build())
            active = call
            checkActive()
            val response = call.execute()
            if (!response.isRedirect) return response
            response.use {
                target = it.header("Location")?.let(target::resolve) ?: throw DownloadError("媒体重定向地址无效")
            }
        }
        throw DownloadError("媒体重定向过多")
    }

    private fun checkStatus(response: Response) {
        if (response.code() != 200 && response.code() != 206) {
            throw DownloadError("下载失败（HTTP ${response.code()}），请重试或换线路")
        }
        if (!response.header("Content-Encoding", "identity").equals("identity", true)) {
            throw DownloadError("不支持该传输编码")
        }
    }

    private fun validator(response: Response): String? =
        response.header("ETag")?.takeIf { it.startsWith('"') && it.endsWith('"') }
            ?: response.header("Last-Modified")?.takeIf { it.isNotBlank() }

    private fun validRange(response: Response, offset: Long, token: String?): Boolean {
        val fields = contentRange.matchEntire(response.header("Content-Range").orEmpty())?.groupValues ?: return false
        val total = fields[3].toLongOrNull() ?: return false
        return token != null && token == validator(response) && fields[1].toLongOrNull() == offset &&
            fields[2].toLongOrNull() == total - 1 && total > offset &&
            response.body()?.contentLength() == total - offset
    }

    private fun saveVideo(response: Response, partial: File, info: File, offset: Long, key: String): SavedMedia {
        if (offset == 0L) {
            FileOutputStream(partial).close()
            info.delete()
            validator(response)?.let { info.writeText("$key\n$it") }
        }
        val length = response.body()?.contentLength() ?: -1L
        val copied = copy(response, partial, offset > 0) { count ->
            val done = offset + count
            report(done, if (length > 0) done.toFloat() / (offset + length) else null, offset + length)
        }
        val bytes = copied + offset
        val extension = extensionFor(response)
        val target = File(directory, requestedFileName(extension))
        publish(partial, target)
        info.delete()
        return SavedMedia(target.name, bytes)
    }

    private fun saveHls(plan: OfflineHls): SavedMedia {
        val signature = digest(plan.playlist + plan.parts.joinToString("\n") { it.url.toString() })
        val marker = File(metadata, "segments")
        if (!marker.isFile || marker.readText() != signature) {
            directory.listFiles()?.filter { isHlsPart(it.name) }
                ?.forEach { if (!it.delete()) throw DownloadError("旧分片清理失败") }
            marker.writeText(signature)
        }
        var bytes = 0L
        val count = plan.parts.size.toFloat()
        val temp = File(directory, "chunk.part")
        plan.parts.forEachIndexed { index, part ->
            checkActive()
            val file = File(directory, part.file)
            if (file.length() == 0L) {
                get(part.url).use { response ->
                    checkStatus(response)
                    if (response.code() != 200) throw DownloadError("分片返回的字节范围不完整")
                    validateMedia(response, prefix(response))
                    val length = response.body()?.contentLength() ?: -1L
                    val copied = copy(response, temp, false) { size ->
                        val fraction = if (length > 0) size.toFloat() / length else 0f
                        report(bytes + size, (index + fraction) / count, -1)
                    }
                    publish(temp, file)
                    if (copied <= 0) throw DownloadError("HLS 分片为空")
                }
            }
            bytes += file.length()
            report(bytes, (index + 1) / count, -1)
        }
        val entry = File(directory, "index.m3u8")
        temp.writeText(plan.playlist)
        publish(temp, entry)
        return SavedMedia(entry.name, bytes + entry.length())
    }

    private fun playlist(response: Response): List<String> {
        val source = response.body()?.source() ?: throw DownloadError("HLS 列表为空")
        if (source.request(4L * 1024 * 1024 + 1)) throw DownloadError("HLS 播放列表过大")
        return OfflineHls.lines(source.readUtf8())
    }

    private fun prefix(response: Response): String {
        var value = response.peekBody(256).string()
        while (value.isNotEmpty() && (value[0] == '\uFEFF' || value[0] == ' ' || value[0] == '\t' || value[0] == '\r' || value[0] == '\n')) {
            value = value.substring(1)
        }
        return value
    }

    private fun mime(response: Response) = response.header("Content-Type").orEmpty().substringBefore(';').lowercase()

    private fun validateMedia(response: Response, prefix: String) {
        val type = mime(response)
        if (type.startsWith("text/") || type.contains("json") || type.contains("xml") ||
            type.contains("dash") || type.startsWith("image/") || type.contains("mpegurl") ||
            prefix.startsWith("#EXTM3U") || prefix.startsWith("<") || prefix.startsWith('{')) {
            throw DownloadError("站源没有返回可下载的媒体文件，请换线路")
        }
    }

    private inline fun copy(response: Response, file: File, append: Boolean, update: (Long) -> Unit): Long {
        val body = response.body() ?: throw DownloadError("下载内容为空")
        val expected = body.contentLength()
        if (expected > 0 && directory.usableSpace > 0 && expected > directory.usableSpace) {
            throw DownloadError("存储空间不足")
        }
        var bytes = 0L
        body.byteStream().use { input ->
            FileOutputStream(file, append).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    bytes += count
                    update(bytes)
                }
            }
        }
        if (bytes == 0L || expected >= 0 && bytes != expected) throw DownloadError("下载内容不完整，请重试")
        return bytes
    }

    private fun publish(temp: File, target: File) {
        checkActive()
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            if (target.exists() && !target.delete()) throw DownloadError("无法替换旧下载文件")
            if (!temp.renameTo(target)) throw DownloadError("无法保存下载文件")
        }
    }

    private fun extensionFor(response: Response): String {
        val path = response.request().url().encodedPath().substringAfterLast('.', "").lowercase()
        return path.takeIf { it in extensions } ?: when (mime(response)) {
            "video/webm" -> "webm"
            "video/x-matroska" -> "mkv"
            "video/quicktime" -> "mov"
            "audio/mpeg" -> "mp3"
            "audio/mp4" -> "m4a"
            else -> requestedName.substringAfterLast('.', "mp4").lowercase().takeIf { it in extensions } ?: "mp4"
        }
    }

    private fun requestedFileName(extension: String): String {
        val base = requestedName.substringBeforeLast('.', requestedName)
        val safeBase = base.ifBlank { "video" }.take(60).trimEnd { it.isHighSurrogate() }
        val name = "$safeBase.$extension"
        return if (isEntry(name)) name else "video.$extension"
    }

    private fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException("下载已停止")
    }

    private fun report(bytes: Long, fraction: Float?, total: Long) {
        val now = System.nanoTime()
        if (lastUpdate == 0L || now - lastUpdate >= 250_000_000L) {
            lastUpdate = now
            progress(DownloadProgress(bytes, total, fraction?.coerceIn(0f, 1f)))
        }
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false)
            .readTimeout(35, TimeUnit.SECONDS).build()
        private val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
        private val ignoredHeaders = setOf(
            "tvbox-format", "x-koreplay-preload-key", "host", "range", "if-range",
            "content-length", "connection", "accept-encoding", "transfer-encoding",
        )
        private val publicHeaders = setOf("user-agent", "referer", "origin", "accept", "accept-language")
        private val extensions = setOf("mp4", "mkv", "webm", "mov", "flv", "m4v", "avi", "ts", "mp3", "m4a", "aac", "flac", "ogg", "wav")
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

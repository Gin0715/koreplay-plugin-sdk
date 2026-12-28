package com.github.tvbox.osc.mobile.ext.videodownload

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

/** 每个任务独占一个目录。只有完整文件或所有 HLS 分片落盘后才发布入口文件。 */
internal class DownloadTransfer(
    private val directory: File,
    private val headers: Map<String, String>,
    private val requestedName: String = "video.mp4",
    private val metadata: File = directory,
    private val storageMode: StorageMode = StorageMode.PRIVATE,
    private val refreshable: Boolean = false,
    private val parallelism: Int = 4,
    private val progress: (DownloadProgress) -> Unit,
) {
    @Volatile private var cancelled = false
    @Volatile private var stopping = false
    private val activeCalls = mutableSetOf<Call>()
    private var lastUpdate = 0L
    private lateinit var origin: HttpUrl

    fun cancel() {
        cancelled = true
        stopRequests()
    }

    private fun stopRequests() {
        val calls = synchronized(activeCalls) {
            stopping = true
            activeCalls.toList()
        }
        calls.forEach { it.cancel() }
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
        val key = digest(mediaIdentity(origin))
        val resume = validatorFile.takeIf { it.isFile }?.readLines()?.takeIf {
            it.size in 2..3 && (it[0] == key || it[0] == digest(origin.toString()) ||
                (refreshable && it[1].startsWith('"') && it.size == 3))
        }
        val offset = if (resume != null) partial.length() else 0L
        val token = resume?.get(1)?.takeIf { it.isNotBlank() }
        val previousLength = resume?.getOrNull(2)?.toLongOrNull()?.takeIf { it > 0 }
        // Without a validator, request a small overlap and check it before appending.
        val overlap = if (token == null || resume[0] != key) minOf(offset, 4096L) else 0L
        var rangeStart = (offset - overlap).takeIf { offset > 0 }
        var base = origin
        lateinit var lines: List<String>
        var allowRanges = offset == 0L
        while (true) {
            var ranges: RangePlan? = null
            val start = rangeStart
            val accepted = withResponse(origin, start, if (start == null) null else token) { response ->
                if (start != null && response.code() in setOf(416, 206)) {
                    if (response.code() != 206 || !validRange(response, start, token, previousLength, partial, overlap)) {
                        return@withResponse false
                    }
                    checkStatus(response)
                    if (overlap > 0) response.body()!!.source().skip(overlap)
                    return saveVideo(response, partial, validatorFile, offset, key, overlap)
                }
                checkStatus(response)
                if (response.code() == 206) throw DownloadError("服务器返回了不完整的文件")
                base = response.request().url()
                val prefix = prefix(response)
                if (!prefix.startsWith("#EXTM3U")) {
                    if (format == "hls" || format.contains("mpegurl") || format.contains("m3u8") ||
                        base.encodedPath().endsWith(".m3u8", true) || mime(response).contains("mpegurl")) {
                        throw DownloadError("HLS 播放列表无效")
                    }
                    validateMedia(response, prefix)
                    if (allowRanges) {
                        ranges = rangePlan(response, key)
                        if (ranges != null) return@withResponse true
                    }
                    DownloadRanges.clear(directory, metadata)
                    return saveVideo(response, partial, validatorFile, 0, key)
                }
                lines = playlist(response)
                true
            }
            val plan = ranges
            if (plan != null) {
                try {
                    return saveRanges(plan)
                } catch (_: UnsupportedRange) {
                    checkActive()
                    DownloadRanges.clear(directory, metadata)
                    allowRanges = false
                    continue
                }
            }
            if (accepted) break
            rangeStart = null
        }

        repeat(4) {
            val variant = OfflineHls.variant(base, lines)
                ?: return saveHls(OfflineHls.media(base, lines))
            withResponse(variant) {
                checkStatus(it)
                if (it.code() != 200) throw DownloadError("HLS 列表不完整")
                base = it.request().url()
                lines = playlist(it)
            }
        }
        throw DownloadError("HLS 播放列表嵌套过深")
    }

    private inline fun <T> withResponse(
        url: HttpUrl, offset: Long? = null, token: String? = null, end: Long? = null, consume: (Response) -> T,
    ): T {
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
            if (offset != null) request.header("Range", "bytes=$offset-${end ?: ""}")
            if (token != null) request.header("If-Range", token)
            val call = client.newCall(request.build())
            synchronized(activeCalls) {
                checkActive()
                activeCalls.add(call)
            }
            try {
                call.execute().use { response ->
                    if (!response.isRedirect) return consume(response)
                    target = response.header("Location")?.let(target::resolve) ?: throw DownloadError("媒体重定向地址无效")
                }
            } finally {
                synchronized(activeCalls) { activeCalls.remove(call) }
            }
        }
        throw DownloadError("媒体重定向过多")
    }

    private fun checkStatus(response: Response) {
        if (response.code() != 200 && response.code() != 206) {
            val wait = retryAfterMillis(response.header("Retry-After"))
            if (wait > 120_000L) throw DownloadError("站源要求较长等待，请稍后再继续")
            throw DownloadError("下载失败（HTTP ${response.code()}），请重试或换线路",
                retryable = response.code() in setOf(403, 408, 410, 429, 500, 502, 503, 504),
                retryAfterMs = if (response.code() == 429) maxOf(3000L, wait) else wait)
        }
        if (!response.header("Content-Encoding", "identity").equals("identity", true)) {
            throw DownloadError("不支持该传输编码")
        }
    }

    private fun validator(response: Response): String? =
        response.header("ETag")?.takeIf { it.startsWith('"') && it.endsWith('"') }
            ?: response.header("Last-Modified")?.takeIf { it.isNotBlank() }

    private fun validRange(response: Response, start: Long, token: String?, previousLength: Long?,
                           partial: File, overlap: Long): Boolean {
        val fields = contentRange.matchEntire(response.header("Content-Range").orEmpty())?.groupValues ?: return false
        val total = fields[3].toLongOrNull() ?: return false
        if (fields[1].toLongOrNull() != start || fields[2].toLongOrNull() != total - 1 ||
            total <= partial.length() || response.body()?.contentLength() != total - start ||
            (previousLength != null && previousLength != total)) return false
        if (token != null && token != validator(response)) return false
        if (token != null && overlap == 0L) return true
        if (overlap <= 0 || previousLength == null) return false
        val tail = ByteArray(overlap.toInt())
        RandomAccessFile(partial, "r").use { it.seek(start); it.readFully(tail) }
        return tail.contentEquals(response.peekBody(overlap).bytes())
    }

    private class UnsupportedRange : java.io.IOException()

    private fun rangePlan(response: Response, identity: String): RangePlan? {
        val total = response.body()?.contentLength() ?: return null
        if (total < 8L * 1024 * 1024 || !response.header("Accept-Ranges").equals("bytes", true)) return null
        val etag = response.header("ETag")?.takeIf { it.length > 2 && it.startsWith('"') && it.endsWith('"') }
            ?: return null
        // 站源任务按独立任务目录隔离，重新取址后仍需匹配强 ETag、文件长度和开头内容。
        val scope = if (refreshable) "episode" else identity
        val signature = digest("$scope\n$total\n$etag\n" + digest(response.peekBody(4096).bytes()))
        return RangePlan(total, etag, signature, extensionFor(response))
    }

    private fun saveRanges(plan: RangePlan): SavedMedia {
        val state = DownloadRanges(plan, directory, metadata)
        try {
            parallelFor(DownloadRanges.COUNT) { i ->
                val from = state.position(i)
                val end = state.start(i + 1) - 1
                if (from > end) return@parallelFor
                withResponse(origin, from, plan.etag, end) { response ->
                    if (response.code() == 200 || response.code() == 416) throw UnsupportedRange()
                    checkStatus(response)
                    val body = response.body() ?: throw UnsupportedRange()
                    if (response.header("Content-Range") != "bytes $from-$end/${plan.total}" ||
                        response.header("ETag") != plan.etag || body.contentLength() != end - from + 1) {
                        throw UnsupportedRange()
                    }
                    validateMedia(response, "")
                    RandomAccessFile(state.file, "rw").use { output ->
                        output.seek(from)
                        val input = body.byteStream()
                        val buffer = ByteArray(128 * 1024)
                        var left = end - from + 1
                        while (left > 0) {
                            checkActive()
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (n < 0) throw java.io.EOFException()
                            output.write(buffer, 0, n)
                            left -= n
                            state.advance(i, n) { done -> report(done, done.toFloat() / plan.total, plan.total) }
                        }
                    }
                }
            }
        } finally {
            state.checkpoint()
        }
        if (!state.complete()) throw DownloadError("分段文件不完整，请继续下载", retryable = true)
        val target = File(directory, requestedFileName(plan.extension))
        publish(state.file, target)
        DownloadRanges.clear(directory, metadata)
        File(directory, "video.part").delete()
        File(metadata, "resume").delete()
        return SavedMedia(target.name, plan.total)
    }

    private fun saveVideo(response: Response, partial: File, info: File, offset: Long, key: String, overlap: Long = 0): SavedMedia {
        val length = (response.body()?.contentLength() ?: -1L) - overlap
        if (offset == 0L) {
            FileOutputStream(partial).close()
            info.delete()
            val token = validator(response)
            if (token != null || length > 0) info.writeText("$key\n${token.orEmpty()}\n$length")
        }
        val copied = copy(response, partial, offset > 0, overlap) { count ->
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

    private fun mediaIdentity(url: HttpUrl): String {
        val stable = url.newBuilder().fragment(null)
        for (name in url.queryParameterNames()) {
            val lower = name.lowercase()
            if (lower in temporaryParameters || lower.startsWith("x-amz-") || lower.startsWith("x-oss-")) {
                stable.removeAllQueryParameters(name)
            }
        }
        return stable.build().toString()
    }

    /** Only standard identity keys delivered by the source are eligible for offline playback. */
    private fun readHlsKey(key: HlsKey): ByteArray {
        checkActive()
        return withResponse(key.url) { response ->
            if (response.code() != 200 || response.cacheControl().noStore()) {
                throw DownloadError("站源未提供允许离线保存的 HLS 密钥")
            }
            val data = response.peekBody(17).bytes()
            if (data.size != 16 || mime(response).contains("html") || mime(response).contains("json")) {
                throw DownloadError("站源未返回有效的 AES-128 密钥")
            }
            data
        }
    }

    private fun saveHls(plan: OfflineHls): SavedMedia {
        val encrypted = plan.keys.isNotEmpty()
        if (encrypted && storageMode == StorageMode.SYSTEM) {
            throw DownloadError("标准 AES-128 HLS 暂不支持自选目录，请选择应用私有存储或公共目录")
        }
        val privatePlaylist = encrypted && storageMode == StorageMode.PUBLIC
        if (privatePlaylist && metadata.canonicalFile.toPath().startsWith(directory.canonicalFile.toPath())) {
            throw DownloadError("离线密钥需要独立的应用私有目录")
        }
        val keys = plan.keys.associate { it.file to readHlsKey(it) }
        val signature = digest(plan.playlist + plan.parts.joinToString("\n") { mediaIdentity(it.url) } +
            keys.values.joinToString("") { digest(it) })
        val marker = File(metadata, "segments")
        val resuming = marker.isFile && marker.readText() == signature
        if (!resuming) {
            directory.listFiles()?.filter { isHlsPart(it.name.removeSuffix(".part")) }
                ?.forEach { if (!it.delete()) throw DownloadError("旧分片清理失败") }
            metadata.listFiles()?.filter { isHlsKey(it.name.removeSuffix(".part")) }
                ?.forEach { if (!it.delete()) throw DownloadError("旧密钥清理失败") }
            marker.writeText(signature)
        }
        for ((name, data) in keys) {
            val temp = File(metadata, "$name.part")
            temp.writeBytes(data)
            publish(temp, File(metadata, name))
        }

        val pending = mutableListOf<HlsPart>()
        var resumed = 0L
        for (part in plan.parts) {
            checkActive()
            val file = File(directory, part.file)
            val size = if (resuming) file.length() else 0L
            if (size > 0 && (!part.encrypted || size % 16L == 0L) && file.isFile) resumed += size
            else pending += part
        }
        val tracker = SegmentProgress(resumed, plan.parts.size - pending.size, plan.parts.size)
        if (pending.isNotEmpty()) parallelFor(pending.size) { downloadPart(pending[it], tracker) }
        checkActive()
        val entry = File(if (privatePlaylist) metadata else directory, "index.m3u8")
        val temp = File(entry.parentFile, "index.m3u8.part")
        try {
            temp.writeText(if (privatePlaylist) plan.playlistForPublicParts(directory) else plan.playlist)
            publish(temp, entry)
        } finally {
            temp.delete()
        }
        return SavedMedia(entry.name, tracker.bytes + entry.length(), privatePlaylist)
    }

    // 每个任务最多创建四个工作线程。先失败的请求立即中止同组，全部退出后才能重试或删除。
    private fun parallelFor(size: Int, action: (Int) -> Unit) {
        val count = minOf(parallelism.coerceIn(1, 4), size)
        val pool = Executors.newFixedThreadPool(count)
        val workers = ExecutorCompletionService<Unit>(pool)
        val cursor = AtomicInteger()
        var success = false
        try {
            repeat(count) {
                workers.submit {
                    while (true) {
                        checkActive()
                        val index = cursor.getAndIncrement()
                        if (index >= size) break
                        action(index)
                    }
                }
            }
            repeat(count) { workers.take().get() }
            success = true
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } finally {
            if (!success) stopRequests()
            pool.shutdownNow()
            var interrupted = false
            while (!pool.isTerminated) {
                try {
                    pool.awaitTermination(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            stopping = false
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun downloadPart(part: HlsPart, tracker: SegmentProgress) {
        val temp = File(directory, "${part.file}.part")
        try {
            withResponse(part.url) { response ->
                checkStatus(response)
                if (response.code() != 200) throw DownloadError("分片返回的字节范围不完整")
                validateMedia(response, if (part.encrypted) "" else prefix(response))
                val length = response.body()?.contentLength() ?: -1L
                var previous = 0L
                val copied = copy(response, temp, false) { size ->
                    val delta = size - previous
                    tracker.advance(delta, if (length > 0) delta.toDouble() / length else 0.0)
                    previous = size
                }
                if (part.encrypted && copied % 16L != 0L) throw DownloadError("加密的 HLS 分片不完整")
                publish(temp, File(directory, part.file))
                if (length <= 0) tracker.advance(0, 1.0)
            }
        } finally {
            temp.delete()
        }
    }

    private inner class SegmentProgress(var bytes: Long, completed: Int, private val count: Int) {
        private var parts = completed.toDouble()

        @Synchronized
        fun advance(delta: Long, fraction: Double) {
            bytes += delta
            parts += fraction
            report(bytes, (parts / count).toFloat().coerceAtMost(0.999f), -1)
        }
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

    private inline fun copy(response: Response, file: File, append: Boolean, consumed: Long = 0, update: (Long) -> Unit): Long {
        val body = response.body() ?: throw DownloadError("下载内容为空")
        val expected = body.contentLength() - consumed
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
        if (cancelled || stopping || Thread.currentThread().isInterrupted) throw InterruptedIOException("下载已停止")
    }

    private fun report(bytes: Long, fraction: Float?, total: Long) {
        val now = System.nanoTime()
        if (lastUpdate == 0L || now - lastUpdate >= 250_000_000L) {
            lastUpdate = now
            progress(DownloadProgress(bytes, total, fraction))
        }
    }

    companion object {
        private fun retryAfterMillis(header: String?): Long {
            val value = header?.trim() ?: return 0L
            value.toLongOrNull()?.let { return it.coerceIn(0L, 121L) * 1000L }
            return runCatching {
                val date = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", java.util.Locale.US).parse(value)
                maxOf(0L, (date?.time ?: 0L) - System.currentTimeMillis())
            }.getOrDefault(0L)
        }
        private val client = OkHttpClient.Builder().followRedirects(false)
            .readTimeout(35, TimeUnit.SECONDS).build()
        private val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
        private val ignoredHeaders = setOf(
            "tvbox-format", "x-koreplay-preload-key", "host", "range", "if-range",
            "content-length", "connection", "accept-encoding", "transfer-encoding",
        )
        private val publicHeaders = setOf("user-agent", "referer", "origin", "accept", "accept-language")
        private val extensions = setOf("mp4", "mkv", "webm", "mov", "flv", "m4v", "avi", "ts", "mp3", "m4a", "aac", "flac", "ogg", "wav")
        private val temporaryParameters = setOf(
            "token", "expires", "expire", "expiry", "sign", "signature", "auth_key", "wssecret", "wstime",
            "timestamp", "hdnts", "hdnea", "policy", "key-pair-id",
        )
        private fun digest(value: String) = digest(value.toByteArray())
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

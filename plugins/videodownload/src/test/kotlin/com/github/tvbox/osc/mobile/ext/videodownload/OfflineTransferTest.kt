package com.github.tvbox.osc.mobile.ext.videodownload

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val handlers = Executors.newFixedThreadPool(12)
    private val base = "http://127.0.0.1:${server.address.port}"
    private val requests = CopyOnWriteArrayList<String>()

    @After fun stop() {
        server.stop(0)
        handlers.shutdownNow()
    }

    private fun serve(handler: HttpExchange.() -> Unit) {
        server.executor = handlers
        server.createContext("/") { exchange ->
            requests += exchange.requestURI.toString()
            exchange.use { it.handler() }
        }
        server.start()
    }

    private fun HttpExchange.reply(data: String, type: String = "video/mp4", code: Int = 200) {
        responseHeaders.set("Content-Type", type)
        sendResponseHeaders(code, data.toByteArray().size.toLong())
        responseBody.write(data.toByteArray())
    }

    private fun transfer(headers: Map<String, String> = emptyMap()) = DownloadTransfer(folder.root, headers) {}
    private fun file(name: String) = File(folder.root, name)

    // 并发下载不保证第一片先落盘。等它完成，再让另一个请求失败以验证恢复。
    private fun awaitPart(part: File) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!part.isFile && System.nanoTime() < deadline) Thread.sleep(5)
    }

    @Test fun directStreamPreservesMediaHeadersAndRemovesInternalHeaders() {
        var received = emptyMap<String, String>()
        serve {
            received = requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
            reply("sample")
        }
        val saved = transfer(mapOf("TVBox-Format" to "mp4", "X-Koreplay-Preload-Key" to "key",
            "Referer" to "https://example.org/", "Cookie" to "demo=1", "Range" to "bytes=200-")).download("$base/movie.mp4?t=123")
        assertEquals("https://example.org/", received["referer"])
        assertEquals("demo=1", received["cookie"])
        assertFalse(received.containsKey("range"))
        assertFalse(received.containsKey("tvbox-format"))
        assertFalse(received.containsKey("x-koreplay-preload-key"))
        assertEquals(SavedMedia("video.mp4", 6), saved)
        assertEquals("sample", file(saved.name).readText())
    }

    @Test fun partialMediaResumesOnlyWithExactRangeAndValidator() = exerciseResume(true)
    @Test fun rangeIgnoredRestartsWithoutAppendingFullResponse() = exerciseResume(false)
    @Test fun resumesTwiceWithNewSignaturesAndNoEtag() = exerciseUnvalidatedResume(false)
    @Test fun changedOverlapDiscardsIncompatiblePartialFile() = exerciseUnvalidatedResume(true)

    private fun exerciseUnvalidatedResume(changed: Boolean) {
        val original = "abcdefgh".repeat(65536)
        val final = if (changed) "ABCDEFGH".repeat(65536) else original
        val starts = CopyOnWriteArrayList<Int>()
        serve {
            val body = if (requestURI.query == "sign=last") final else original
            val offset = requestHeaders.getFirst("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toInt()
            starts += offset ?: -1
            if (offset != null) {
                responseHeaders.set("Content-Range", "bytes $offset-${body.lastIndex}/${body.length}")
                runCatching { reply(body.substring(offset), code = 206) }
            } else runCatching { reply(body) }
        }
        fun pause(signature: String): Long {
            lateinit var active: DownloadTransfer
            active = DownloadTransfer(folder.root, emptyMap()) { active.cancel() }
            assertThrows(IOException::class.java) { active.download("$base/media.mp4?sign=$signature") }
            return file("video.part").length()
        }
        val first = pause("first")
        val second = pause("second")
        assertTrue(first > 0 && second > first)
        val saved = transfer().download("$base/media.mp4?sign=last")
        assertEquals(listOf(-1, maxOf(0, first.toInt() - 4096), maxOf(0, second.toInt() - 4096)) +
            (if (changed) listOf(-1) else emptyList()), starts.toList())
        assertEquals(final, file(saved.name).readText())
        assertEquals(final.length.toLong(), saved.bytes)
    }

    private fun HttpExchange.replyVideo(content: String, honorRange: Boolean = true) {
        responseHeaders.set("ETag", "\"v1\"")
        val range = requestHeaders.getFirst("Range")
        if (range == null) {
            runCatching { reply(content) } // The client pauses during this response.
        } else if (honorRange) {
            val offset = range.substringAfter("bytes=").substringBefore('-').toInt()
            responseHeaders.set("Content-Range", "bytes $offset-${content.lastIndex}/${content.length}")
            reply(content.substring(offset), code = 206)
        } else reply(content)
    }

    private fun exerciseResume(honorRange: Boolean) {
        val content = "12345678".repeat(65536)
        var range: String? = null
        var validator: String? = null
        serve {
            range = requestHeaders.getFirst("Range")
            validator = requestHeaders.getFirst("If-Range")
            replyVideo(content, honorRange)
        }
        lateinit var first: DownloadTransfer
        first = DownloadTransfer(folder.root, emptyMap()) { first.cancel() }
        assertThrows(IOException::class.java) { first.download("$base/movie.mp4") }
        assertFalse(file("video.mp4").exists())
        val bytes = file("video.part").length()
        assertTrue(bytes in 1 until content.length.toLong())
        val saved = transfer().download("$base/movie.mp4")
        assertEquals("bytes=$bytes-", range)
        assertEquals("\"v1\"", validator)
        assertEquals(content, file(saved.name).readText())
    }

    @Test fun redirectedMasterUsesHighestBandwidthAndRewritesMapAndSegments() {
        serve {
            when (requestURI.path) {
                "/entry" -> {
                    responseHeaders.set("Location", "/media/master.m3u8")
                    sendResponseHeaders(302, -1)
                }
                "/media/master.m3u8" -> reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=300\nlow.m3u8\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=800\nhigh/list.m3u8", "application/vnd.apple.mpegurl")
                "/media/high/list.m3u8" -> reply("#EXTM3U\n#EXT-X-TARGETDURATION:8\n" +
                    "#EXT-X-MAP:URI=\"../init.mp4\"\n#EXTINF:7,\n1.m4s?token=a\n" +
                    "#EXT-X-DISCONTINUITY\n#EXTINF:6,\n/2.m4s\n#EXT-X-ENDLIST", "text/plain")
                else -> reply(requestURI.toString())
            }
        }
        val saved = transfer().download("$base/entry")
        val index = file(saved.name).readText()
        assertEquals("index.m3u8", saved.name)
        assertTrue(index.contains("#EXT-X-MAP:URI=\"init0.mp4\""))
        assertTrue(index.contains("#EXT-X-DISCONTINUITY"))
        assertFalse(index.contains("http"))
        assertFalse(index.contains("token"))
        assertEquals("/media/init.mp4", file("init0.mp4").readText())
        assertEquals("/media/high/1.m4s?token=a", file("seg0.m4s").readText())
        assertEquals("/2.m4s", file("seg1.m4s").readText())
    }

    @Test fun incompleteHlsHasNoPlayableEntryAndRetryReusesCompletedParts() {
        serve {
            when (requestURI.path) {
                "/vod" -> reply("#EXTM3U\n#EXTINF:1,\na.ts\n#EXTINF:2,\nb.ts\n#EXT-X-ENDLIST")
                "/a.ts" -> reply("first")
                else -> {
                    awaitPart(file("seg0.ts"))
                    reply("second", code = if (requests.count { it == "/b.ts" } == 1) 503 else 200)
                }
            }
        }
        assertThrows(DownloadError::class.java) { transfer().download("$base/vod") }
        assertFalse(file("index.m3u8").exists())
        assertEquals("first", file("seg0.ts").readText())
        transfer().download("$base/vod")
        assertEquals(1, requests.count { it == "/a.ts" })
        assertEquals(2, requests.count { it == "/b.ts" })
        assertTrue(file("index.m3u8").readText().endsWith("#EXT-X-ENDLIST\n"))
    }

    @Test fun malformedUnsupportedAndLiveSourcesNeverPublishMedia() {
        serve {
            when (requestURI.path) {
                "/live" -> reply("#EXTM3U\n#EXTINF:3,\nseg.ts")
                "/encrypted" -> reply("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:3,\nseg.ts\n#EXT-X-ENDLIST")
                "/range" -> reply("#EXTM3U\n#EXTINF:3,\n#EXT-X-BYTERANGE:30@0\nseg.ts\n#EXT-X-ENDLIST")
                "/partial" -> reply("partial", code = 206)
                else -> reply("<html>login</html>", "text/html")
            }
        }
        for (path in listOf("live", "encrypted", "range", "partial", "blocked.mp4", "dash.mpd")) {
            assertThrows(DownloadError::class.java) { transfer().download("$base/$path") }
        }
        assertEquals(1, requests.count { it == "/key" })
        assertFalse(requests.contains("/seg.ts"))
        assertFalse(file("index.m3u8").exists())
        assertFalse(file("video.mp4").exists())
    }

    @Test fun separateAudioPlaylistIsRejectedBeforeFetchingEitherTrack() {
        serve {
            reply(
                "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"main\",URI=\"audio.m3u8\"\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=800,AUDIO=\"audio\"\nvideo.m3u8",
                "application/vnd.apple.mpegurl",
            )
        }
        val error = assertThrows(DownloadError::class.java) { transfer().download("$base/master.m3u8") }
        assertTrue(error.message.orEmpty().contains("分离音轨"))
        assertEquals(listOf("/master.m3u8"), requests.toList())
        assertFalse(file("index.m3u8").exists())
    }

    @Test fun redirectToAnotherOriginDoesNotForwardPrivateHeaders() {
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var received = emptySet<String>()
        other.createContext("/") { exchange ->
            received = exchange.requestHeaders.keys.map { it.lowercase() }.toSet()
            exchange.use { it.reply("media") }
        }
        other.start()
        try {
            serve {
                responseHeaders.set("Location", "http://127.0.0.1:${other.address.port}/cdn.mp4")
                sendResponseHeaders(302, -1)
            }
            transfer(mapOf("Cookie" to "demo=1", "Authorization" to "demo", "X-Private" to "demo",
                "User-Agent" to "player")).download("$base/entry")
            assertFalse("cookie" in received)
            assertFalse("authorization" in received)
            assertFalse("x-private" in received)
            assertTrue("user-agent" in received)
        } finally {
            other.stop(0)
        }
    }

    @Test fun changedHlsPlanDoesNotMixPreviouslySavedSegments() {
        serve {
            when (requestURI.path) {
                "/vod" -> {
                    val first = if (requests.count { it == "/vod" } == 1) "old" else "new"
                    reply("#EXTM3U\n#EXTINF:1,\n$first.ts\n#EXTINF:2,\nb.ts\n#EXT-X-ENDLIST")
                }
                "/b.ts" -> {
                    awaitPart(file("seg0.ts"))
                    reply("second", code = if (requests.count { it == "/b.ts" } == 1) 503 else 200)
                }
                else -> reply(requestURI.path)
            }
        }
        assertThrows(DownloadError::class.java) { transfer().download("$base/vod") }
        transfer().download("$base/vod")
        assertEquals("/new.ts", file("seg0.ts").readText())
    }

    @Test fun privateAesHlsResumesAfterSignatureChangeAndKeepsLocalKeyReferences() {
        val key = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val segment = ByteArray(64).apply { this[0] = '<'.code.toByte() }
        val store = DownloadStore(folder.root)
        val task = selection().plan(setOf(0), emptyList()).single()
        store.save(task)
        val target = store.directory(task.id)
        fun privateTransfer() = DownloadTransfer(target, emptyMap(), storageMode = StorageMode.PRIVATE) {}
        serve {
            val query = requestURI.query
            when (requestURI.path) {
                "/list" -> reply("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:5\n" +
                    "#EXT-X-KEY:METHOD=AES-128,URI=\"k?file=a,b&$query\",KEYFORMAT=\"identity\"\n" +
                    "#EXTINF:1,\na.ts?$query\n" +
                    "#EXT-X-KEY:METHOD=AES-128,URI=\"k?file=a,b&$query\",IV=0x12\n" +
                    "#EXTINF:1,\nb.ts?$query\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:1,\nc.ts\n#EXT-X-ENDLIST")
                "/k" -> { sendResponseHeaders(200, 16); responseBody.write(key) }
                "/b.ts" -> if (query == "token=old") {
                    awaitPart(File(target, "seg0.ts"))
                    reply("retry", code = 503)
                }
                    else { sendResponseHeaders(200, 64); responseBody.write(segment) }
                "/a.ts" -> { sendResponseHeaders(200, 64); responseBody.write(segment) }
                "/c.ts" -> reply("plain")
                else -> reply("unexpected", code = 404)
            }
        }
        assertThrows(DownloadError::class.java) { privateTransfer().download("$base/list?token=old") }
        assertFalse(File(target, "index.m3u8").exists())
        val saved = privateTransfer().download("$base/list?token=new")
        assertEquals(1, requests.count { it.startsWith("/a.ts") })
        assertEquals(2, requests.count { it.startsWith("/k?") })
        val playlist = File(target, saved.name).readText()
        assertTrue(playlist.contains("#EXT-X-MEDIA-SEQUENCE:5"))
        assertTrue(playlist.contains("URI=\"key0.bin\",IV=0x12"))
        assertTrue(playlist.contains("#EXT-X-KEY:METHOD=NONE"))
        assertFalse(playlist.contains("token") || playlist.contains(base))
        assertTrue(key.contentEquals(File(target, "key0.bin").readBytes()))
        assertArrayEquals(segment, File(target, "seg0.ts").readBytes())
        assertEquals("plain", File(target, "seg2.ts").readText())
        store.save(task.copy(status = DownloadStatus.DONE, entry = saved.name))
        assertEquals(DownloadStatus.DONE, store.load { target }.single().status)
        assertTrue(File(target, "key0.bin").delete())
        assertEquals(DownloadStatus.FAILED, store.load { target }.single().status)
    }

    @Test fun refusesProtectedOrNonCacheableKeysAndNeverWritesKeysToSharedStorage() {
        serve {
            when (requestURI.path) {
                "/key" -> {
                    responseHeaders.set("Cache-Control", "no-store")
                    sendResponseHeaders(200, 16)
                    responseBody.write(ByteArray(16))
                }
                "/short" -> reply("invalid")
                else -> {
                    val uri = if (requestURI.path == "/invalid") "short" else "key"
                    val extra = if (requestURI.path == "/drm") ",KEYFORMAT=\"vendor.drm\"" else ""
                    reply("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"$uri\"$extra\n#EXTINF:1,\ns.ts\n#EXT-X-ENDLIST")
                }
            }
        }
        val shared = folder.newFolder("shared")
        val metadata = folder.newFolder("metadata")
        assertThrows(DownloadError::class.java) {
            DownloadTransfer(shared, emptyMap(), metadata = metadata, storageMode = StorageMode.PUBLIC) {}.download("$base/shared")
        }
        assertTrue(shared.list()!!.isEmpty() && metadata.list()!!.isEmpty())
        assertEquals(listOf("/shared", "/key"), requests.take(2))
        for (path in listOf("drm", "invalid", "no-store")) {
            assertThrows(DownloadError::class.java) {
                DownloadTransfer(folder.root, emptyMap(), storageMode = StorageMode.PRIVATE) {}.download("$base/$path")
            }
        }
        assertEquals(2, requests.count { it == "/key" })
        assertFalse(requests.contains("/s.ts"))
        assertFalse(file("key0.bin").exists() || file("index.m3u8").exists())
    }

    @Test fun publicAesHlsSurvivesRestartAndRenameWithoutPublishingKeysOrPrivatePaths() {
        val key = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val root = folder.newFolder("metadata")
        val store = DownloadStore(root)
        val task = selection().plan(setOf(0), emptyList()).single().copy(storage = StorageMode.PUBLIC)
        val media = folder.newFolder("影片 #1 100% [测试]", publicFolderName(task))
        val workspace = store.directory(task.id)
        store.save(task)
        serve {
            when (requestURI.path) {
                "/list" -> reply("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\",IV=0x12\n" +
                    "#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:1,\na.m4s\n#EXT-X-ENDLIST")
                "/key" -> { sendResponseHeaders(200, key.size.toLong()); responseBody.write(key) }
                else -> reply("encrypted-seg!!!")
            }
        }
        val saved = DownloadTransfer(media, emptyMap(), metadata = workspace, storageMode = StorageMode.PUBLIC) {}
            .download("$base/list")
        server.stop(0)
        assertTrue(saved.privatePlaylist)
        assertEquals(setOf("init0.mp4", "seg0.m4s"), media.list()!!.toSet())
        val done = task.copy(status = DownloadStatus.DONE, entry = saved.name, bytes = saved.bytes,
            fraction = 1f, privatePlaylist = saved.privatePlaylist)
        store.save(done)
        val restarted = DownloadStore(root)
        assertEquals(done, restarted.load { media }.single())
        val entry = restarted.playableFile(done, media)!!
        val lines = entry.readLines()
        assertEquals("#EXT-X-KEY:METHOD=AES-128,URI=\"key0.bin\",IV=0x12", lines.single { it.startsWith("#EXT-X-KEY:") })
        assertTrue(key.contentEquals(File(entry.parentFile, "key0.bin").readBytes()))
        val map = lines.single { it.startsWith("#EXT-X-MAP:") }.substringAfter('"').substringBefore('"')
        val segment = lines.single { !it.startsWith('#') }
        assertTrue(segment.contains("%23") && segment.contains("%25") && segment.contains("%20"))
        assertEquals(File(media, "init0.mp4"), File(URI(map)))
        assertEquals("encrypted-seg!!!", File(URI(segment)).readText())
        assertEquals(File(media, "seg0.m4s"), File(URI(segment)))
        val renamed = done.copy(entry = "本地影片.m3u8")
        assertTrue(entry.renameTo(renamed.entryFile(media, workspace)))
        restarted.save(renamed)
        assertEquals(renamed, DownloadStore(root).load { media }.single())
        val local = restarted.playableFile(renamed, media)!!
        val original = local.readText()
        local.writeText(original.replace(segment, segment.replace("seg0.m4s", "../seg0.m4s")))
        assertNull(restarted.playableFile(renamed, media))
        local.writeText(original)
        File(URI(segment)).writeText("partial")
        assertNull(restarted.playableFile(renamed, media))
        assertTrue(File(URI(segment)).delete())
        assertEquals(DownloadStatus.FAILED, restarted.load { media }.single().status)
        val other = task.copy(id = UUID.randomUUID().toString())
        store.save(other)
        val personal = File(media, renamed.entry).apply { writeText("personal") }
        File(media, "seg1.ts.part").writeText("partial")
        assertTrue(deletePublicMedia(media, renamed.entry, renamed.privatePlaylist))
        assertTrue(restarted.delete(renamed.id))
        assertFalse(workspace.exists())
        assertTrue(store.directory(other.id).isDirectory)
        assertEquals(listOf(personal), media.listFiles()!!.toList())
    }

    @Test fun rejectsUntrustedPublicKeyReferencesAndUnsupportedEncryptedDestinations() {
        val store = DownloadStore(folder.newFolder("metadata"))
        val media = folder.newFolder("public")
        val task = selection().plan(setOf(0), emptyList()).single().copy(
            storage = StorageMode.PUBLIC, status = DownloadStatus.DONE, entry = "index.m3u8")
        store.save(task)
        val workspace = store.directory(task.id)
        val key = File(workspace, "key0.bin").apply { writeBytes(ByteArray(16)) }
        File(media, "seg0.ts").writeText("media")
        for (ref in listOf(key.toURI().toString(), "../key0.bin", "key0.bin")) {
            File(media, task.entry).writeText("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"$ref\"\n" +
                "#EXTINF:1,\nseg0.ts\n#EXT-X-ENDLIST")
            assertNull(store.playableFile(task, media))
        }
        serve { reply("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:1,\ns.ts\n#EXT-X-ENDLIST") }
        for (mode in listOf(StorageMode.SYSTEM, StorageMode.PUBLIC)) {
            assertThrows(DownloadError::class.java) {
                DownloadTransfer(media, emptyMap(), storageMode = mode) {}.download("$base/list")
            }
        }
        assertEquals(listOf("/list", "/list"), requests.toList())
        assertFalse(File(media, "key0.bin").exists())
    }

    @Test fun hlsSegmentsUseControlledParallelRequestsAndPublishInPlaylistOrder() {
        val entered = CountDownLatch(4)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val updates = CopyOnWriteArrayList<DownloadProgress>()
        val paths = (0..8).map { "$it.ts" }
        serve {
            if (requestURI.path == "/list") {
                reply("#EXTM3U\n" + paths.joinToString("") { "#EXTINF:1,\n$it\n" } + "#EXT-X-ENDLIST")
            } else {
                val now = active.incrementAndGet()
                maximum.updateAndGet { maxOf(it, now) }
                entered.countDown()
                entered.await(5, TimeUnit.SECONDS)
                try {
                    if (requestURI.path == "/0.ts") awaitPart(file("seg1.ts"))
                    Thread.sleep(160)
                    reply(requestURI.path.removePrefix("/"))
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val saved = DownloadTransfer(folder.root, emptyMap()) { updates += it }.download("$base/list")
        assertEquals(4, maximum.get())
        val entries = file(saved.name).readLines().filter { it.endsWith(".ts") }
        assertEquals(paths.indices.map { "seg$it.ts" }, entries)
        assertEquals(paths, entries.map(::file).map(File::readText))
        assertEquals(file(saved.name).length() + paths.sumOf { it.length }, saved.bytes)
        assertTrue(updates.size >= 2)
        assertTrue(updates.zipWithNext().all { (a, b) -> a.bytes < b.bytes && a.fraction!! <= b.fraction!! })
    }

    @Test fun pausingHlsDrainsInFlightRequestsBeforeResume() = exerciseInterruptedParts(false)
    @Test fun failingHlsStopsBlockedSiblingsAndPreservesCompletedParts() = exerciseInterruptedParts(true)

    private fun exerciseInterruptedParts(fail: Boolean) {
        val blocked = CountDownLatch(3)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val transfer = transfer()
        serve {
            when {
                requestURI.path == "/list" -> reply("#EXTM3U\n" +
                    (0..4).joinToString("") { "#EXTINF:1,\n$it.ts\n" } + "#EXT-X-ENDLIST")
                requestURI.path == "/0.ts" || requests.count { it == "/list" } > 1 -> reply("segment")
                fail && requestURI.path == "/4.ts" -> {
                    blocked.await(5, TimeUnit.SECONDS)
                    reply("retry", code = 503)
                }
                else -> {
                    sendResponseHeaders(200, 4096)
                    responseBody.write(ByteArray(512))
                    responseBody.flush()
                    if (requestURI.path != "/4.ts") blocked.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
        }
        try {
            val result = pool.submit<Throwable?> { runCatching { transfer.download("$base/list") }.exceptionOrNull() }
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            awaitPart(file("seg0.ts"))
            if (!fail) transfer.cancel()
            val failure = result.get(4, TimeUnit.SECONDS)
            assertTrue(failure is IOException)
            if (fail) assertTrue(failure is DownloadError && failure.retryable)
            assertFalse(file("index.m3u8").exists())
            assertTrue(folder.root.list()!!.none { it.endsWith(".part") })
            assertEquals("segment", file("seg0.ts").readText())
            transfer().download("$base/list")
            assertEquals(1, requests.count { it == "/0.ts" })
            assertEquals(5, file("index.m3u8").readLines().count { it.endsWith(".ts") })
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun queueLimitsThreeHttpJobsAndIsolatesPauseResumeAndRemoval() = runBlocking {
        val firstThree = CountDownLatch(3)
        val nextTwo = CountDownLatch(2)
        val release = CountDownLatch(1)
        val root = folder.newFolder("queue")
        val store = DownloadStore(root)
        val tasks = (0..4).map { index ->
            DownloadTask(UUID.randomUUID().toString(), "task $index", classifyVideoSource("$base/$index.mp4"))
        }
        val rows = tasks.associateBy { it.id }.toMutableMap()
        val starts = mutableListOf<String>()
        serve {
            if (requestURI.path in setOf("/3.mp4", "/4.mp4")) nextTwo.countDown() else firstThree.countDown()
            release.await(10, TimeUnit.SECONDS)
            runCatching { reply(requestURI.path) }
        }
        lateinit var queue: DownloadQueue
        queue = DownloadQueue(this, { rows.values.toList() }, { 3 }) { task ->
            starts += task.id
            rows[task.id] = task.copy(status = DownloadStatus.DOWNLOADING)
            val transfer = DownloadTransfer(store.directory(task.id), emptyMap()) {}
            queue.track(task.id, transfer)
            try {
                val saved = withContext(Dispatchers.IO) { transfer.download(task.source.raw) }
                rows[task.id] = task.copy(status = DownloadStatus.DONE, entry = saved.name)
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                throw failure
            }
        }
        try {
            queue.start()
            assertTrue(withContext(Dispatchers.IO) { firstThree.await(5, TimeUnit.SECONDS) })
            assertEquals(tasks.take(3).map { it.id }, starts)
            val paused = tasks[0]
            val removed = tasks[1]
            rows[paused.id] = paused.copy(status = DownloadStatus.PAUSED)
            queue.cancel(paused.id)
            val oldJob = queue.job(removed.id)!!
            rows.remove(removed.id)
            queue.cancel(removed.id)
            withTimeout(4000) { oldJob.join() }
            assertTrue(store.delete(removed.id))
            assertTrue(withContext(Dispatchers.IO) { nextTwo.await(5, TimeUnit.SECONDS) })
            assertEquals(DownloadStatus.DOWNLOADING, rows[tasks[2].id]?.status)
            rows[paused.id] = paused
            queue.start()
            assertEquals(5, starts.size)
            release.countDown()
            withTimeout(5000) {
                while (rows.values.any { it.status != DownloadStatus.DONE }) kotlinx.coroutines.delay(10)
            }
            assertEquals(2, starts.count { it == paused.id })
            assertFalse(store.directory(removed.id).exists())
            for (task in rows.values) {
                assertEquals(URI(task.source.raw).path, File(store.directory(task.id), task.entry).readText())
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun cloudRangesResumeAcrossRotatedLinksAndPreserveEveryByte() {
        val data = ByteArray(9 * 1024 * 1024 + 37) { ((it * 17 + 1) % 251).toByte() }
        val firstWave = CountDownLatch(3)
        val resumed = CopyOnWriteArrayList<Long>()
        val ranges = AtomicInteger()
        serve {
            responseHeaders.set("Accept-Ranges", "bytes")
            responseHeaders.set("ETag", "\"stable\"")
            val range = requestHeaders.getFirst("Range")
            if (range == null) {
                sendResponseHeaders(200, data.size.toLong())
                runCatching { responseBody.write(data) }
            } else {
                val bounds = range.removePrefix("bytes=").split('-')
                val start = bounds.first().toInt()
                val end = bounds.last().toInt()
                ranges.incrementAndGet()
                if (requestURI.path == "/first") {
                    firstWave.countDown()
                    firstWave.await(4, TimeUnit.SECONDS)
                } else resumed += start.toLong()
                responseHeaders.set("Content-Range", "bytes $start-$end/${data.size}")
                sendResponseHeaders(206, (end - start + 1).toLong())
                runCatching { responseBody.write(data, start, end - start + 1) }
            }
        }
        lateinit var initial: DownloadTransfer
        initial = DownloadTransfer(folder.root, emptyMap(), refreshable = true) { initial.cancel() }
        assertThrows(IOException::class.java) { initial.download("$base/first") }
        assertEquals(3, ranges.get())
        assertTrue(file("ranges").isFile)
        val saved = DownloadTransfer(folder.root, emptyMap(), refreshable = true) {}.download("$base/second")
        assertTrue(resumed.any { it % (data.size / 3) != 0L })
        assertArrayEquals(data, file(saved.name).readBytes())
        assertFalse(file("ranges").exists() || file("video.ranges.part").exists())
    }

    @Test fun incompatibleRangesFallBackToSingleStreamWithoutMixingData() {
        val data = ByteArray(8 * 1024 * 1024) { 7 }
        val attempts = AtomicInteger()
        serve {
            responseHeaders.set("Accept-Ranges", "bytes")
            responseHeaders.set("ETag", "\"stable\"")
            if (requestHeaders.getFirst("Range") != null) {
                attempts.incrementAndGet()
                reply("ignored")
            } else {
                sendResponseHeaders(200, data.size.toLong())
                runCatching { responseBody.write(data) }
            }
        }
        val saved = transfer().download("$base/large.mp4")
        assertTrue(attempts.get() > 0)
        assertArrayEquals(data, file(saved.name).readBytes())
        assertFalse(file("video.ranges.part").exists())
    }

    @Test fun cloudThrottlingHonorsRetryAfterAndRefreshesAddresses() = runBlocking {
        val original = selection().plan(setOf(0), emptyList()).single()
        val task = original.copy(episode = original.episode!!.copy(flag = "夸克网盘"))
        val waits = mutableListOf<Long>()
        var resolves = 0
        serve {
            if (requestURI.path == "/4") reply("ok") else {
                responseHeaders.set("Retry-After", "6")
                reply("limited", code = 429)
            }
        }
        val saved = task.transferWithRetry(null, resolve = { _, _ -> MediaRequest("$base/${++resolves}", emptyMap()) },
            onRetry = { waits += it }) { transfer().download(it.url) }
        assertEquals(listOf(6000L, 6000L, 16000L), waits)
        assertEquals("ok", file(saved.name).readText())
    }

    @Test fun firstTransientFailureRefreshesEpisodeOnceWithoutManualRetry() = runBlocking {
        serve { if (requestURI.path == "/first") reply("busy", code = 503) else reply("ready") }
        val task = selection().plan(setOf(0), emptyList()).single()
        var attempts = 0
        var retries = 0
        val saved = task.transferWithRetry(null, resolve = { _, _ ->
            MediaRequest(if (attempts++ == 0) "$base/first" else "$base/second", emptyMap())
        }, onRetry = { retries++ }) { transfer(it.headers).download(it.url) }
        assertEquals(1, retries)
        assertEquals("ready", file(saved.name).readText())
        assertEquals(listOf("/first", "/second"), requests.toList())
    }

    @Test fun retryIsBoundedAndSkipsCancellationAndUnsupportedResults() = runBlocking {
        val task = selection().plan(setOf(0), emptyList()).single()
        for ((problem, calls) in listOf(
            DownloadError("取址超时", retryable = true) to 2,
            IOException("interrupted") to 2,
            kotlinx.coroutines.CancellationException("pause") to 1,
            DownloadError("unsupported") to 1,
        )) {
            var attempts = 0
            val failure = runCatching {
                task.transferWithRetry(null, resolve = { _, _ -> attempts++; throw problem },
                    onRetry = {}) { error("no transfer expected") }
            }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(calls, attempts)
        }
    }

    @Test fun automaticEpisodeResolvesWhenRunAndRefreshesOnRetry() = runBlocking {
        val headers = CopyOnWriteArrayList<String>()
        serve {
            headers += requestHeaders.getFirst("Referer").orEmpty()
            if (requestURI.path == "/expired") reply("expired", code = 403) else reply("episode")
        }
        val task = selection().plan(setOf(0), emptyList()).single()
        var calls = 0
        val resolve: suspend (EpisodeKey, Int) -> MediaRequest = { key, index ->
            assertEquals("id-1", key.episode)
            assertEquals("高清", key.quality)
            assertEquals(1, index)
            calls++
            MediaRequest(if (calls == 1) "$base/expired" else "$base/fresh", mapOf("Referer" to "https://example.org/"))
        }
        val first = task.resolveMedia(null, resolve)
        assertThrows(DownloadError::class.java) { transfer(first.headers).download(first.url) }
        val retry = task.resolveMedia(null, resolve)
        assertEquals("episode", file(transfer(retry.headers).download(retry.url).name).readText())
        assertEquals(2, calls)
        assertEquals(listOf("/expired", "/fresh"), requests.toList())
        assertEquals(listOf("https://example.org/", "https://example.org/"), headers.toList())
    }

    @Test fun twoUnplayedEpisodesResumeAfterRestartAndReopenOffline() = runBlocking {
        val content = "12345678".repeat(65536)
        val ranges = CopyOnWriteArrayList<String>()
        serve {
            when (requestURI.path) {
                "/first.mp4" -> {
                    requestHeaders.getFirst("Range")?.let { ranges += it }
                    replyVideo(content)
                }
                "/second.m3u8" -> reply("#EXTM3U\n#EXTINF:1,\npart.ts\n#EXT-X-ENDLIST", "application/vnd.apple.mpegurl")
                "/part.ts" -> reply("second episode", "video/mp2t")
                else -> reply("unexpected", code = 404)
            }
        }

        val unplayed = selection().copy(playing = -1, qualityIndex = 0, reversed = false)
        val batch = unplayed.plan(setOf(0, 1), emptyList())
        assertEquals(listOf("id-1", "id-2"), batch.map { it.episode!!.episode })
        val store = DownloadStore(folder.root)
        batch.forEach(store::save)
        val resolved = mutableListOf<String>()
        val resolve: suspend (EpisodeKey, Int) -> MediaRequest = { key, quality ->
            resolved += key.episode
            val path = if (key.episode == "id-1") "first.mp4" else "second.m3u8"
            parseDirectPlayResult(JSONObject().put("parse", 0).put("url", "$base/$path"), quality)
        }
        val first = batch.first()
        val initial = first.resolveMedia(null, resolve)
        val dir = store.directory(first.id)
        lateinit var transfer: DownloadTransfer
        transfer = DownloadTransfer(dir, initial.headers) { transfer.cancel() }
        assertThrows(IOException::class.java) { transfer.download(initial.url) }
        val partial = File(dir, "video.part").length()
        assertTrue(partial in 1 until content.length.toLong())
        assertFalse(File(dir, "video.mp4").exists())

        val restarted = DownloadStore(folder.root)
        val paused = restarted.load { restarted.directory(it.id) }.associateBy { it.id }
        assertEquals(partial, paused.getValue(first.id).bytes)
        assertTrue(paused.values.all { it.status == DownloadStatus.PAUSED })
        for (original in batch) {
            val task = paused.getValue(original.id)
            val request = task.resolveMedia(null, resolve)
            val target = restarted.directory(task.id)
            val saved = DownloadTransfer(target, request.headers) {}.download(request.url)
            restarted.save(task.copy(status = DownloadStatus.DONE, entry = saved.name, bytes = saved.bytes))
            assertFalse(File(target, "task.json").readText().contains(base))
        }
        assertEquals(listOf("id-1", "id-1", "id-2"), resolved)
        assertEquals(listOf("bytes=$partial-"), ranges.toList())
        server.stop(0)

        val offline = DownloadStore(folder.root)
        val done = offline.load { offline.directory(it.id) }
        assertEquals(2, done.size)
        assertTrue(done.all { it.status == DownloadStatus.DONE })
        assertTrue(unplayed.plan(setOf(0, 1), done).isEmpty())
        assertEquals(content, File(dir, "video.mp4").readText())
        val hls = offline.directory(batch.last().id)
        val segment = File(hls, "index.m3u8").readLines().single { !it.startsWith('#') }
        assertEquals("seg0.ts", segment)
        assertEquals("second episode", File(hls, segment).readText())
    }

    @Test fun immediateRequestIsUsedOnlyForMatchedEpisodeAndRejectsLive() = runBlocking {
        val task = selection().plan(setOf(0, 1), emptyList()).first()
        val playing = MediaRequest("$base/current", mapOf("Referer" to "https://example.org/"))
        assertEquals("id-2", task.episode!!.episode)
        assertEquals(playing, task.resolveMedia(playing) { _, _ -> error("unexpected resolve") })
        val failure = runCatching { task.resolveMedia(playing.copy(live = true)) }.exceptionOrNull()
        assertTrue(failure is DownloadError)
    }

    private fun selection(): EpisodeSelection {
        val key = EpisodeKey("api", "site", "film", "route", "id-1", "高清")
        return EpisodeSelection("影片", listOf(
            EpisodeChoice(key, "第1集"), EpisodeChoice(key.copy(episode = "id-2"), "第2集"),
            EpisodeChoice(key, "重复项"),
        ), 1, 1, true)
    }

    @Test fun ordersCurrentFirstAndDeduplicatesPerSourceAndQuality() {
        val selection = selection()
        val batch = selection.plan(setOf(0, 1, 2), emptyList())
        assertEquals(listOf("id-2", "id-1"), batch.map { it.episode!!.episode })
        assertTrue(selection.plan(setOf(0, 1), batch).isEmpty())
        val original = selection.choices.first()
        val key = original.key
        for (other in listOf(key.copy(api = "other"), key.copy(source = "other"), key.copy(vod = "other"),
            key.copy(flag = "other"), key.copy(quality = "标清"))) {
            val changed = selection.copy(choices = listOf(original.copy(key = other)))
            assertEquals(other, changed.plan(setOf(0), batch).single().episode)
        }
    }

    @Test fun storeRestoresInterruptedJobsAndDetectsMissingFiles() {
        val store = DownloadStore(folder.root)
        val task = selection().plan(setOf(0), emptyList()).single().copy(status = DownloadStatus.DOWNLOADING)
        store.save(task.copy(source = VideoSource("temporary-address", VideoSourceType.EPISODE),
            headers = mapOf("Cookie" to "private", "Referer" to "ephemeral")))
        val json = File(store.directory(task.id), "task.json").readText()
        assertFalse(json.contains("temporary-address") || json.contains("private") || json.contains("ephemeral"))
        assertEquals(task.copy(status = DownloadStatus.PAUSED), store.load { store.directory(it.id) }.single())
        val done = task.copy(status = DownloadStatus.DONE, entry = "video.mp4", bytes = 1, fraction = 1f)
        store.save(done)
        assertEquals(DownloadStatus.FAILED, store.load { store.directory(it.id) }.single().status)
        File(store.directory(done.id), done.entry).writeText("x")
        assertEquals(done, store.load { store.directory(it.id) }.single())
        assertThrows(IllegalArgumentException::class.java) { store.directory("../bad") }
    }

    @Test fun publicLocationIsPinnedAndOnlyGeneratedFilesAreRemoved() {
        val store = DownloadStore(folder.newFolder("metadata"))
        val media = folder.newFolder("public")
        val task = selection().plan(setOf(0), emptyList()).single().copy(
            storage = StorageMode.PUBLIC, status = DownloadStatus.DONE, entry = "video.mp4", bytes = 1, fraction = 1f,
        )
        store.save(task)
        File(media, task.entry).writeText("x")
        File(media, "video.mkv").writeText("personal")
        File(media, "segment-notes.txt").writeText("personal")
        assertEquals(task, store.load { media }.single())
        assertTrue(deletePublicMedia(media, task.entry))
        assertEquals(setOf("video.mkv", "segment-notes.txt"), media.list()!!.toSet())
        assertEquals(DownloadStatus.FAILED, store.load { media }.single().status)
    }

    @Test fun publicHlsKeepsResumeMetadataPrivateAndDoesNotTouchOtherFiles() {
        val privateDir = folder.newFolder("private")
        val media = folder.newFolder("movies")
        File(media, "initial.txt").writeText("personal")
        serve {
            if (requestURI.path == "/list") reply("#EXTM3U\n#EXTINF:1,\na.ts\n#EXT-X-ENDLIST")
            else reply("segment")
        }
        val saved = DownloadTransfer(media, emptyMap(), metadata = privateDir, storageMode = StorageMode.PUBLIC) {}.download("$base/list")
        assertEquals("index.m3u8", saved.name)
        assertTrue(File(privateDir, "segments").isFile)
        assertEquals(setOf("index.m3u8", "seg0.ts", "initial.txt"), media.list()!!.toSet())
        assertTrue(deletePublicMedia(media, saved.name))
        assertEquals(listOf("initial.txt"), media.list()!!.toList())
    }

    @Test fun missingHlsSegmentOrInitMarksTaskForRetry() {
        val store = DownloadStore(folder.root)
        val task = selection().plan(setOf(0), emptyList()).single().copy(
            status = DownloadStatus.DONE, entry = "index.m3u8",
        )
        store.save(task)
        val dir = store.directory(task.id)
        File(dir, task.entry).writeText("#EXTM3U\n#EXT-X-MAP:URI=\"init0.mp4\"\n#EXTINF:1,\nseg0.m4s\n#EXT-X-ENDLIST")
        File(dir, "seg0.m4s").writeText("segment")
        assertEquals(DownloadStatus.FAILED, store.load { dir }.single().status)
        File(dir, "init0.mp4").writeText("init")
        assertEquals(DownloadStatus.DONE, store.load { dir }.single().status)
        File(dir, "seg0.m4s").delete()
        assertEquals(DownloadStatus.FAILED, store.load { dir }.single().status)
    }
}

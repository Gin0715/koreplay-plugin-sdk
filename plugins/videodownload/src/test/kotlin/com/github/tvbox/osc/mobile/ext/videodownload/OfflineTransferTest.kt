package com.github.tvbox.osc.mobile.ext.videodownload

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val base = "http://127.0.0.1:${server.address.port}"
    private val requests = CopyOnWriteArrayList<String>()

    @After fun stop() = server.stop(0)

    private fun serve(handler: HttpExchange.() -> Unit) {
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

    private fun exerciseResume(honorRange: Boolean) {
        val content = "12345678".repeat(65536)
        var range: String? = null
        var validator: String? = null
        serve {
            responseHeaders.set("ETag", "\"v1\"")
            val start = requestHeaders.getFirst("Range")
            if (start == null) {
                runCatching { reply(content) }
            } else {
                range = start
                validator = requestHeaders.getFirst("If-Range")
                val offset = start.substringAfter("bytes=").substringBefore('-').toInt()
                if (honorRange) {
                    responseHeaders.set("Content-Range", "bytes $offset-${content.length - 1}/${content.length}")
                    reply(content.substring(offset), code = 206)
                } else reply(content)
            }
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
                else -> reply("second", code = if (requests.count { it == "/b.ts" } == 1) 503 else 200)
            }
        }
        assertThrows(DownloadError::class.java) { transfer().download("$base/vod") }
        assertFalse(file("index.m3u8").exists())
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
        assertFalse(requests.contains("/key"))
        assertFalse(requests.contains("/seg.ts"))
        assertFalse(file("index.m3u8").exists())
        assertFalse(file("video.mp4").exists())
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
                "/b.ts" -> reply("second", code = if (requests.count { it == "/b.ts" } == 1) 503 else 200)
                else -> reply(requestURI.path)
            }
        }
        assertThrows(DownloadError::class.java) { transfer().download("$base/vod") }
        transfer().download("$base/vod")
        assertEquals("/new.ts", file("seg0.ts").readText())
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
        val saved = DownloadTransfer(media, emptyMap(), metadata = privateDir) {}.download("$base/list")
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

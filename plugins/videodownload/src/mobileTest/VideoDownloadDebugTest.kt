package com.github.tvbox.osc.mobile.ext.videodownload

import com.github.tvbox.osc.mobile.BuildConfig
import com.github.tvbox.osc.mobile.extension.MobileExtensions
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs in app-mobile's UniversalDebug JVM test suite, using its own registry and media fixtures. */
class VideoDownloadDebugTest {
    @get:Rule val output = TemporaryFolder()

    @Test fun mobileHostLoadsDownloadEntryPoints() {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("videodownload" in BuildConfig.DEBUG_EXTENSIONS.split(','))
        val registry = MobileExtensions.registry
        assertTrue("videodownload" !in MobileExtensions.failures)
        assertEquals("下载", registry.navTabs.single { it.id == "videodownload.tab" }.label)
        assertEquals("下载", registry.detailTabs.single { it.id == "videodownload.detail" }.title)
        assertEquals("离线下载", registry.settingsEntries.single { it.id == "videodownload.settings" }.title)
        assertNotNull(registry.page("videodownload.manager"))
    }

    @Test fun privatePlaylistRestoresOriginalFixtureBytesAfterServerShutdown() = roundTrip(StorageMode.PRIVATE)

    @Test fun publicSegmentsRestoreOriginalFixtureBytesAfterServerShutdown() = roundTrip(StorageMode.PUBLIC)

    private fun roundTrip(storage: StorageMode) {
        val source = File("src/androidTest/assets/media3/hls/segment-00.ts").readBytes()
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val sequence = 17L
        fun iv(number: Long) = IvParameterSpec(ByteBuffer.allocate(16).putLong(0).putLong(number).array())
        val encrypted = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, key, iv(sequence))
            doFinal(source)
        }
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$sequence\n" +
            "#EXT-X-KEY:METHOD=AES-128,URI=\"media.key\"\n#EXTINF:0.512,\nclip.ts\n#EXT-X-ENDLIST\n"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        for ((name, bytes) in mapOf("list.m3u8" to playlist.toByteArray(), "media.key" to key.encoded, "clip.ts" to encrypted)) {
            server.createContext("/$name") { exchange ->
                exchange.use {
                    it.sendResponseHeaders(200, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
        }
        val folder = output.newFolder("private-aes")
        val media = if (storage == StorageMode.PUBLIC) output.newFolder("Movies 影片 #1 [a] 100%") else folder
        server.start()
        val saved = try {
            DownloadTransfer(media, emptyMap(), metadata = folder, storageMode = storage) {}
                .download("http://127.0.0.1:${server.address.port}/list.m3u8")
        } finally {
            server.stop(0)
        }
        assertEquals(storage == StorageMode.PUBLIC, saved.privatePlaylist)
        if (storage == StorageMode.PUBLIC) assertEquals(listOf("seg0.ts"), media.list()!!.toList())
        val entry = File(folder, saved.name)
        val local = entry.readLines()
        val keyFile = local.single { it.startsWith("#EXT-X-KEY:") }.substringAfter("URI=\"").substringBefore('"')
        val localSequence = local.single { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }.substringAfter(':').toLong()
        val segment = File(entry.toURI().resolve(local.single { !it.startsWith('#') })).readBytes()
        assertArrayEquals(encrypted, segment)
        val restored = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(File(folder, keyFile).readBytes(), "AES"), iv(localSequence))
            doFinal(segment)
        }
        assertArrayEquals(source, restored)
    }

    @Test fun downloadsMobileFixturesAndKeepsEverySegmentOffline() {
        val assets = File("src/androidTest/assets")
        val mp4 = File(assets, "drama-preload-test.mp4")
        val hls = File(assets, "media3/hls")
        val playlist = File(hls, "index.m3u8")
        val parts = playlist.readLines().filter { it.isNotBlank() && !it.startsWith('#') }
        assertTrue(mp4.length() > 0 && parts.isNotEmpty())
        val files = listOf(mp4, playlist) + parts.map { File(hls, it) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        files.forEach { file ->
            server.createContext("/" + file.name) { exchange ->
                exchange.use {
                    val mime = when (file.extension) {
                        "m3u8" -> "application/vnd.apple.mpegurl"
                        "ts" -> "video/mp2t"
                        else -> "video/mp4"
                    }
                    it.responseHeaders.set("Content-Type", mime)
                    it.sendResponseHeaders(200, file.length())
                    it.responseBody.write(file.readBytes())
                }
            }
        }
        val base = "http://127.0.0.1:${server.address.port}"
        val direct = output.newFolder("direct")
        val offline = output.newFolder("offline")
        server.start()
        try {
            DownloadTransfer(direct, emptyMap()) {}.download("$base/${mp4.name}")
            DownloadTransfer(offline, emptyMap()) {}.download("$base/${playlist.name}")
        } finally {
            server.stop(0)
        }
        assertArrayEquals(mp4.readBytes(), File(direct, "video.mp4").readBytes())
        val entries = File(offline, "index.m3u8").readLines().filter { it.isNotBlank() && !it.startsWith('#') }
        assertEquals(parts.indices.map { "seg$it.ts" }, entries)
        parts.forEachIndexed { index, name ->
            assertArrayEquals(File(hls, name).readBytes(), File(offline, entries[index]).readBytes())
        }
    }
}

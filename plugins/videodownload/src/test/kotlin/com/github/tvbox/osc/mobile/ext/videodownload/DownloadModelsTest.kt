package com.github.tvbox.osc.mobile.ext.videodownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.HttpUrl

class DownloadModelsTest {
    @Test
    fun classifiesHttpDirectLinks() {
        val source = classifyVideoSource("https://cdn.example.test/video.mp4?token=abc")
        assertEquals(VideoSourceType.HTTP, source.type)
        assertEquals("https://cdn.example.test/video.mp4?token=abc", source.normalized)
    }

    @Test
    fun identifiesMagnetCloudAndDrmSources() {
        assertEquals(VideoSourceType.MAGNET, classifyVideoSource("magnet:?xt=urn:btih:abc").type)
        assertEquals(VideoSourceType.CLOUD, classifyVideoSource("https://pan.baidu.com/s/abc").type)
        assertEquals(VideoSourceType.DRM, classifyVideoSource("widevine://asset").type)
    }

    @Test
    fun suggestsSafeVideoFileNames() {
        val name = suggestedVideoName("  A:/B?  ", classifyVideoSource("https://cdn.example.test/movie.mkv"))
        assertEquals("A B.mkv", name)
        assertTrue(name.none { it in "\\/:*?\"<>|" })
    }

    @Test
    fun fallsBackToMp4WhenUrlHasNoUsefulExtension() {
        assertEquals("movie.mp4", suggestedVideoName("movie", classifyVideoSource("https://cdn.example.test/play?id=1")))
    }

    @Test
    fun encodesLocalPlaybackUsingTheHostPushFallbackConvention() {
        val id = pushFallbackVodId("A#B\$C\n", "file:///data/user/0/app/files/video.mp4")
        assertEquals("A B C" + "\$" + "file:///data/user/0/app/files/video.mp4", id)
    }

    @Test
    fun recognizesHlsAndParsesHeadersWithoutPersistingCaseDuplicates() {
        assertEquals(VideoSourceType.HLS, classifyVideoSource("https://cdn.example.test/live/index.m3u8").type)
        val headers = parseRequestHeaders("User-Agent: player\nreferer: https://example.test\nUser-Agent: updated")
        assertEquals(2, headers.size)
        assertEquals("updated", headers["user-agent"])
        assertEquals("https://example.test", headers["REFERER"])
    }

    @Test
    fun rewritesCompletedHlsToLocalPartsAndRejectsLiveOrDrmPlaylists() {
        val base = HttpUrl.parse("https://cdn.example.test/media/master.m3u8")!!
        val master = OfflineHls.lines("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=400\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900\nhigh.m3u8")
        assertEquals("https://cdn.example.test/media/high.m3u8", OfflineHls.variant(base, master).toString())
        val media = OfflineHls.media(base, OfflineHls.lines("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nseg/a.ts\n#EXT-X-ENDLIST"))
        assertEquals(1, media.parts.size)
        assertTrue(media.playlist.contains("seg0.ts"))
        assertFalse(media.playlist.contains("https://"))
        try {
            OfflineHls.media(base, OfflineHls.lines("#EXTM3U\n#EXTINF:4,\nseg.ts"))
            throw AssertionError("live playlist should be rejected")
        } catch (_: DownloadError) {
        }
        try {
            OfflineHls.media(base, OfflineHls.lines("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key\"\n#EXTINF:4,\nseg.ts\n#EXT-X-ENDLIST"))
            throw AssertionError("SAMPLE-AES should be rejected")
        } catch (_: DownloadError) {
        }
    }
}

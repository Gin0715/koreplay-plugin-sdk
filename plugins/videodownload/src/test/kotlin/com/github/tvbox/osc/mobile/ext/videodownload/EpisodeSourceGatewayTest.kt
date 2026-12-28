package com.github.tvbox.osc.mobile.ext.videodownload

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeSourceGatewayTest {
    @Test
    fun acceptsDirectMediaAndCopiesSafePlaybackHeaders() {
        val request = parseDirectPlayResult(
            JSONObject()
                .put("parse", 0)
                .put("url", "https://cdn.example.test/episode.mp4")
                .put("header", JSONObject().put("Referer", "https://page.example.test").put("Cookie", "session=demo"))
                .put("ua", "player"),
            qualityIndex = 0,
        )
        assertEquals("https://cdn.example.test/episode.mp4", request.url)
        assertEquals("https://page.example.test", request.headers["Referer"])
        assertEquals("session=demo", request.headers["Cookie"])
        assertEquals("player", request.headers["User-Agent"])
    }

    @Test
    fun selectsRequestedPairFromDirectQualityArray() {
        val request = parseDirectPlayResult(
            JSONObject().put("parse", 0).put(
                "url", JSONArray()
                    .put("1080P").put("https://cdn.example.test/1080.mp4")
                    .put("720P").put("https://cdn.example.test/720.mp4"),
            ),
            qualityIndex = 1,
        )
        assertEquals("https://cdn.example.test/720.mp4", request.url)
    }

    @Test
    fun selectsRequestedPairFromSerializedQualityArray() {
        val request = parseDirectPlayResult(
            JSONObject().put("parse", 0).put(
                "url",
                "[\"1080P\",\"video://https://cdn.example.test/1080.mp4\",\"720P\",\"https://cdn.example.test/720.mp4\"]",
            ),
            qualityIndex = 1,
        )
        assertEquals("https://cdn.example.test/720.mp4", request.url)
    }

    @Test
    fun rejectsParserHintsEvenWhenTheUrlLooksDownloadable() {
        for ((name, value) in listOf("jx" to 1, "playUrl" to "https://parser.example.test/")) {
            val result = JSONObject().put("parse", 0).put("url", "https://cdn.example.test/movie.mp4")
                .put(name, value)
            val failure = runCatching { parseDirectPlayResult(result, 0) }.exceptionOrNull()
            assertTrue(name, failure is DownloadError && failure.message.orEmpty().contains("二次解析"))
        }
    }

    @Test
    fun rejectsSecondStageParsingAndNonHttpAddresses() {
        val parsing = runCatching {
            parseDirectPlayResult(
                JSONObject().put("parse", 1).put("url", "https://page.example.test/watch"),
                0,
            )
        }.exceptionOrNull()
        assertTrue(parsing is DownloadError)

        val nonHttp = runCatching {
            parseDirectPlayResult(JSONObject().put("parse", 0).put("url", "file:///video.mp4"), 0)
        }.exceptionOrNull()
        assertTrue(nonHttp is DownloadError)
    }
}

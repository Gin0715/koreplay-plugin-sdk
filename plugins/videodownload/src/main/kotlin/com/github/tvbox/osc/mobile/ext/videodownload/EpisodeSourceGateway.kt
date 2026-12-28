package com.github.tvbox.osc.mobile.ext.videodownload

import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.github.tvbox.osc.api.ApiConfig
import com.github.tvbox.osc.bean.SourceBean
import com.github.tvbox.osc.viewmodel.SourceViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal typealias VideoProgress = (String, String, Float?) -> Unit

/** One route returned by the official source detail call. */
internal data class SourceEpisodeRoute(
    val flag: String,
    val choices: List<EpisodeChoice>,
)

internal data class SourceEpisodeDetail(
    val title: String,
    val api: String,
    val routes: List<SourceEpisodeRoute>,
)

/**
 * Adapter for the public core classes exported by the official SDK.
 *
 * Every request owns a SourceViewModel and a single forever observer. The observer is
 * removed before this function returns or is cancelled, so a late result cannot update
 * a replaced detail tab or a deleted download task.
 */
internal object EpisodeSourceGateway {
    private const val REQUEST_TIMEOUT_MS = 40_000L

    suspend fun loadDetail(sourceKey: String, vodId: String, fallbackTitle: String): SourceEpisodeDetail {
        val source = requireSource(sourceKey)
        val xml = requestLiveData(
            liveData = { it.detailResult },
            request = { it.getDetail(sourceKey, vodId) },
        ) ?: throw DownloadError("站源没有返回详情")
        val video = xml.movie?.videoList.orEmpty().firstOrNull()
            ?: throw DownloadError(xml.msg?.trim().orEmpty().ifBlank { "站源没有返回可下载剧集" })
        val routes = video.urlBean?.infoList.orEmpty().mapIndexedNotNull { routeIndex, info ->
            val episodes = info.beanList.orEmpty().mapIndexedNotNull { episodeIndex, bean ->
                val id = bean.url?.trim().orEmpty()
                if (id.isBlank()) return@mapIndexedNotNull null
                val name = bean.name?.trim().orEmpty().ifBlank { "第${episodeIndex + 1}集" }
                EpisodeChoice(
                    key = EpisodeKey(
                        api = sourceIdentity(source),
                        source = sourceKey,
                        vod = video.id?.trim().orEmpty().ifBlank { vodId },
                        flag = info.flag?.trim().orEmpty(),
                        episode = id,
                        quality = "",
                    ),
                    name = name,
                )
            }
            if (episodes.isEmpty()) return@mapIndexedNotNull null
            SourceEpisodeRoute(
                flag = info.flag?.trim().orEmpty().ifBlank { "线路 ${routeIndex + 1}" },
                choices = episodes,
            )
        }
        if (routes.isEmpty()) throw DownloadError("站源详情没有可用剧集")
        return SourceEpisodeDetail(
            title = video.name?.trim().orEmpty().ifBlank { fallbackTitle }.ifBlank { "未命名影片" },
            api = sourceIdentity(source),
            routes = routes,
        )
    }

    suspend fun resolveEpisode(key: EpisodeKey, qualityIndex: Int): MediaRequest {
        val source = requireSource(key.source)
        val currentIdentity = sourceIdentity(source)
        if (key.api.isNotBlank() && key.api != currentIdentity) {
            throw DownloadError("请切回添加任务时的接口再重试")
        }
        if (key.vod.isBlank() || key.episode.isBlank()) throw DownloadError("剧集标识为空")
        val result = requestLiveData(
            liveData = { it.playResult },
            request = { it.getPlay(key.source, key.flag, "", key.episode, "") },
        ) ?: throw DownloadError("站源没有返回播放地址", retryable = true)
        return parseDirectPlayResult(result, qualityIndex)
    }

    private fun requireSource(sourceKey: String): SourceBean =
        runCatching { ApiConfig.get().getSource(sourceKey) }.getOrNull()
            ?: throw DownloadError("当前宿主没有可用的站源配置")

    private fun sourceIdentity(source: SourceBean): String {
        val key = source.key?.trim().orEmpty()
        val api = source.api?.trim().orEmpty()
        if (api.isBlank()) return "source:$key"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(api.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "source:$key|api:$digest"
    }

    private suspend fun <T : Any> requestLiveData(
        liveData: (SourceViewModel) -> LiveData<T>,
        request: (SourceViewModel) -> Unit,
    ): T? = withContext(Dispatchers.Main.immediate) {
        val source = SourceViewModel()
        // The host explicitly posts null on playback failure.
        val result = CompletableDeferred<T?>()
        val stream = liveData(source)
        val observer = Observer<T?> { value -> result.complete(value) }
        try {
            stream.observeForever(observer)
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                withContext(Dispatchers.IO) { request(source) }
                result.await()
            }
        } finally {
            // Already on Main. Starting another cancellable dispatch here can skip removal.
            stream.removeObserver(observer)
        }
    }
}

/**
 * Accept only a direct media response from playerContent. Web pages, configured parsers,
 * proxy URLs and other second-stage results are kept out of the download queue because
 * the official SDK does not export the host's playback resolver.
 */
internal fun parseDirectPlayResult(result: JSONObject, qualityIndex: Int): MediaRequest {
    val parse = if (result.has("parse")) result.optInt("parse", 1) else 0
    val jx = result.optInt("jx", 0)
    val playUrl = result.optString("playUrl").trim()
    if (parse != 0 || jx != 0 || playUrl.isNotBlank()) {
        throw DownloadError("该线路需要二次解析，官方版插件暂不支持")
    }

    val url = stripVideoScheme(selectDirectUrl(result.opt("url"), qualityIndex))
    if (url.startsWith("push://", ignoreCase = true) ||
        !isHttpUrl(url)
    ) {
        throw DownloadError("站源没有返回可下载的 HTTP/HTTPS 地址")
    }
    val headers = parsePlayHeaders(result).toMutableMap()
    result.optString("format").trim().takeIf { it.isNotEmpty() }?.let { headers["TVBox-Format"] = it }
    return MediaRequest(url, headers, result.optBoolean("isLive") || result.optBoolean("live"))
}

private fun selectDirectUrl(raw: Any?, qualityIndex: Int): String {
    val array = when (raw) {
        is JSONArray -> raw
        is String -> runCatching {
            raw.trim().takeIf { it.startsWith("[") && it.endsWith("]") }?.let(::JSONArray)
        }.getOrNull()
        else -> null
    }
    if (array != null) {
        val items = (0 until array.length()).map { array.optString(it).trim() }
        if (items.size >= 4 && items.size % 2 == 0) {
            val pair = qualityIndex.coerceIn(0, items.size / 2 - 1) * 2 + 1
            return items[pair]
        }
        return items.firstOrNull { isHttpUrl(stripVideoScheme(it)) }
            ?: items.firstOrNull().orEmpty()
    }
    return raw?.toString()?.trim().orEmpty()
}

private fun stripVideoScheme(raw: String): String =
    raw.trim().let { if (it.startsWith("video://", ignoreCase = true)) it.substring(8) else it }.trim()

private fun isHttpUrl(raw: String): Boolean =
    raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)

private fun parsePlayHeaders(json: JSONObject): Map<String, String> {
    val headers = LinkedHashMap<String, String>()
    appendHeaders(headers, json.opt("header"))
    appendHeaders(headers, json.opt("headers"))
    fun copy(name: String, vararg aliases: String) {
        aliases.firstNotNullOfOrNull { alias ->
            json.optString(alias).trim().takeIf { it.isNotEmpty() }
        }?.let { headers[name] = it }
    }
    copy("User-Agent", "User-Agent", "user-agent", "ua")
    copy("Referer", "Referer", "referer")
    copy("Cookie", "Cookie", "cookie")
    return headers
}

private fun appendHeaders(headers: MutableMap<String, String>, raw: Any?) {
    when (raw) {
        is JSONObject -> {
            val keys = raw.keys()
            while (keys.hasNext()) {
                val key = keys.next().trim()
                val value = raw.optString(key).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) headers[key] = value
            }
        }
        is JSONArray -> for (index in 0 until raw.length()) appendHeaders(headers, raw.opt(index))
        is String -> runCatching { JSONObject(raw.trim()) }.getOrNull()?.let { appendHeaders(headers, it) }
    }
}

package com.github.tvbox.osc.mobile.ext.videodownload

import android.os.Bundle
import java.util.UUID

/** 持久化的是站源剧集标识。播放解析产生的地址及请求头只在传输期间存在。 */
internal data class EpisodeKey(
    val api: String, val source: String, val vod: String,
    val flag: String, val episode: String, val quality: String,
)

internal data class MediaRequest(val url: String, val headers: Map<String, String>, val live: Boolean = false)
internal data class EpisodeChoice(val key: EpisodeKey, val name: String)

internal data class EpisodeSelection(
    val title: String,
    val choices: List<EpisodeChoice>,
    val playing: Int,
    val qualityIndex: Int,
    val reversed: Boolean,
) {
    fun plan(selected: Set<Int>, existing: List<DownloadTask>): List<DownloadTask> {
        val known = existing.mapNotNullTo(hashSetOf()) { it.episode }
        return selected.sortedBy { if (it == playing) -1 else it }.mapNotNull { index ->
            val choice = choices.getOrNull(index) ?: return@mapNotNull null
            if (!known.add(choice.key)) return@mapNotNull null
            DownloadTask(
                id = UUID.randomUUID().toString(),
                title = listOf(title, choice.name).filter { it.isNotBlank() }.distinct().joinToString(" · "),
                source = VideoSource("", VideoSourceType.EPISODE),
                episode = choice.key, qualityIndex = qualityIndex,
            )
        }
    }
}

internal fun Bundle.selection(): EpisodeSelection {
    val names = getStringArray("names").orEmpty()
    val key = EpisodeKey(getString("api").orEmpty(), getString("source").orEmpty(),
        getString("vod").orEmpty(), getString("flag").orEmpty(), "", getString("quality").orEmpty())
    val choices = getStringArray("episodes").orEmpty().mapIndexed { index, id ->
        EpisodeChoice(key.copy(episode = id), names.getOrNull(index) ?: "第${index + 1}集")
    }
    return EpisodeSelection(getString("title").orEmpty(), choices, getInt("playing", -1),
        getInt("qualityIndex"), getBoolean("reversed"))
}

internal fun Bundle.media(): MediaRequest {
    getString("error")?.let { throw DownloadError(it) }
    val headers = getBundle("headers")
    return MediaRequest(getString("url").orEmpty(),
        headers?.keySet()?.associateWith { headers.getString(it).orEmpty() }.orEmpty(), getBoolean("live"))
}

internal suspend fun requestEpisode(key: EpisodeKey, qualityIndex: Int): MediaRequest {
    val resolve = VideoDownloadApi.resolve ?: throw DownloadError("请更新支持选集下载的宿主")
    return resolve(Bundle().apply {
        putString("api", key.api)
        putString("source", key.source)
        putString("vod", key.vod)
        putString("flag", key.flag)
        putString("episode", key.episode)
        putString("quality", key.quality)
        putInt("qualityIndex", qualityIndex)
    }).media()
}

internal suspend fun DownloadTask.resolveMedia(
    immediate: MediaRequest?,
    resolve: suspend (EpisodeKey, Int) -> MediaRequest = { key, index -> requestEpisode(key, index) },
): MediaRequest {
    val media = when {
        episode == null -> MediaRequest(source.normalized ?: source.raw, headers)
        immediate != null -> immediate
        else -> resolve(episode, qualityIndex)
    }
    if (media.live) throw DownloadError("不支持下载直播")
    if (!(media.url.startsWith("http://", true) || media.url.startsWith("https://", true))) {
        throw DownloadError("仅支持 HTTP 或 HTTPS 点播地址")
    }
    return media
}

package com.github.tvbox.osc.mobile.ext.videodownload

import java.util.UUID
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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

internal suspend fun requestEpisode(key: EpisodeKey, qualityIndex: Int): MediaRequest =
    EpisodeSourceGateway.resolveEpisode(key, qualityIndex)

private val cloudRoutes = Regex("网盘|云盘|夸克|阿里|天翼|迅雷|百度|115|123盘|quark|alipan|aliyun|baidu|uc盘|^uc(?:$|[^a-z])", RegexOption.IGNORE_CASE)

/** 网盘线路出现临时错误时重新取址，服务端指定的等待时间优先。 */
internal suspend fun DownloadTask.transferWithRetry(
    immediate: MediaRequest?,
    resolve: suspend (EpisodeKey, Int) -> MediaRequest = { key, index -> requestEpisode(key, index) },
    onRetry: suspend (Long) -> Unit,
    transfer: suspend (MediaRequest) -> SavedMedia,
): SavedMedia {
    val cloud = episode != null && (cloudRoutes.containsMatchIn(episode.flag) || cloudRoutes.containsMatchIn(episode.source))
    val retries = if (cloud) 3 else 1
    for (attempt in 0..retries) {
        currentCoroutineContext().ensureActive()
        var resolving = true
        try {
            val request = resolveMedia(if (attempt == 0) immediate else null, resolve)
            currentCoroutineContext().ensureActive()
            resolving = false
            return transfer(request)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException) throw failure
            val retryable = when (failure) {
                is DownloadError -> failure.retryable
                is java.io.FileNotFoundException, is java.nio.file.FileSystemException,
                is javax.net.ssl.SSLException -> false
                else -> resolving || failure is IOException
            }
            if (attempt == retries || !retryable) {
                if (resolving && failure !is DownloadError) throw DownloadError("站源取址失败，请重试或换线路")
                throw failure
            }
            val wait = if (cloud) 1000L shl (attempt * 2) else 750L
            onRetry(maxOf(wait, (failure as? DownloadError)?.retryAfterMs ?: 0L))
        }
    }
    error("下载重试次数异常")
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

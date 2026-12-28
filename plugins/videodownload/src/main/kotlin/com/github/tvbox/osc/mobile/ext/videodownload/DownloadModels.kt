package com.github.tvbox.osc.mobile.ext.videodownload

import android.net.Uri
import java.io.File
import java.net.URI as JavaUri
import java.util.TreeMap
import java.util.Locale

internal enum class VideoSourceType { EPISODE, HTTP, HLS, MAGNET, CLOUD, DRM, UNKNOWN }

internal enum class DownloadStatus {
    WAITING_DIRECTORY,
    QUEUED,
    RESOLVING,
    DOWNLOADING,
    PAUSED,
    DONE,
    FAILED,
    CANCELLED,
    UNSUPPORTED,
}

internal enum class StorageMode(val label: String) { PRIVATE("应用私有存储"), PUBLIC("公共目录保存"), SYSTEM("自选目录") }

internal data class VideoSource(
    val raw: String,
    val type: VideoSourceType,
    val normalized: String? = null,
    val message: String? = null,
)

internal data class DownloadTask(
    val id: String,
    val title: String,
    val source: VideoSource,
    val headers: Map<String, String> = emptyMap(),
    val episode: EpisodeKey? = null,
    val qualityIndex: Int = 0,
    val storage: StorageMode = StorageMode.PRIVATE,
    val tree: String? = null,
    val created: Long = System.currentTimeMillis(),
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val bytes: Long = 0,
    val total: Long = -1,
    val fraction: Float? = null,
    val entry: String = "",
    val privatePlaylist: Boolean = false,
    val publishedEntryUri: String? = null,
    val publishedDirectoryUri: String? = null,
    val message: String? = null,
) {
    val label: String get() = title.ifBlank { "未命名视频" }
    val active: Boolean get() = when (status) {
        DownloadStatus.WAITING_DIRECTORY, DownloadStatus.QUEUED,
        DownloadStatus.RESOLVING, DownloadStatus.DOWNLOADING -> true
        else -> false
    }
}

internal data class LocalVideoFile(
    val name: String,
    val size: Long,
    val modified: Long,
    val uri: Uri? = null,
    val path: String? = null,
    val taskId: String? = null,
    val title: String = name,
)

internal data class DownloadProgress(val bytes: Long = 0, val total: Long = -1, val fraction: Float? = null)

internal data class SavedMedia(val name: String, val bytes: Long, val privatePlaylist: Boolean = false)

internal fun DownloadTask.entryFile(media: File, workspace: File): File =
    File(if (privatePlaylist) workspace else media, entry)

internal data class PublishedMedia(val entryUri: String, val directoryUri: String)

internal fun parseRequestHeaders(text: String): Map<String, String> = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply {
    for (rawLine in text.split('\n')) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith('#')) continue
        val separator = line.indexOf(':')
        if (separator > 0) {
            val name = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            if (name.isNotBlank() && value.isNotBlank()) put(name, value)
        }
    }
}

internal fun classifyVideoSource(raw: String): VideoSource {
    val text = raw.trim()
    if (text.isBlank()) return VideoSource(text, VideoSourceType.UNKNOWN, message = "请输入视频地址")
    val lower = text.lowercase(Locale.ROOT)
    if (lower.startsWith("magnet:?")) {
        return VideoSource(text, VideoSourceType.MAGNET, message = "磁力链接需要 BT provider")
    }
    if (lower.startsWith("drm:") || lower.startsWith("widevine:") || lower.startsWith("playready:")) {
        return VideoSource(text, VideoSourceType.DRM, message = "受 DRM 保护的内容不能由插件导出文件")
    }
    val uri = runCatching { JavaUri(text) }.getOrNull()
    val scheme = uri?.scheme?.lowercase(Locale.ROOT)
    if (scheme == "http" || scheme == "https") {
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        val cloudHosts = listOf(
            "alipan.com", "aliyundrive.com", "pan.baidu.com", "drive.uc.cn", "quark.cn",
            "115.com", "cloud.189.cn", "drive.google.com", "mega.nz",
        )
        if (cloudHosts.any { host == it || host.endsWith(".$it") }) {
            return VideoSource(text, VideoSourceType.CLOUD, text,
                "网盘链接需要对应 provider 解析为已授权的直链")
        }
        val path = uri.path.orEmpty()
        val hls = path.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)
        return VideoSource(text, if (hls) VideoSourceType.HLS else VideoSourceType.HTTP, text)
    }
    return VideoSource(text, VideoSourceType.UNKNOWN, message = "仅支持 HTTP/HTTPS 点播地址")
}

internal fun suggestedVideoName(title: String, source: VideoSource): String {
    val cleanTitle = title.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
        .replace(Regex("\\s+"), " ").trim().ifBlank { "video" }.take(180)
    val extension = source.normalized?.let { runCatching { JavaUri(it).path.orEmpty().substringAfterLast('/') }.getOrNull() }
        ?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        ?.takeIf { it.matches(Regex("[a-z0-9]{2,5}")) && it !in setOf("html", "htm", "m3u8", "mpd") }
        ?: if (source.type == VideoSourceType.HLS) "m3u8" else "mp4"
    return "$cleanTitle.$extension"
}

/** The host's push_fallback source expects a sanitized title before the local URI. */
internal fun pushFallbackVodId(title: String, uri: String): String {
    val cleanTitle = title.replace(Regex("[#$\\p{Cntrl}]"), " ").trim().ifBlank { "离线视频" }
    return cleanTitle + "\$" + uri
}

private val partName = Regex("""(?:seg[0-9]+\.(?:ts|m4s)|init[0-9]+\.mp4)""")
internal fun isHlsPart(name: String): Boolean = partName.matches(name)
private val keyName = Regex("""key[0-9]+\.bin""")
internal fun isHlsKey(name: String): Boolean = keyName.matches(name)
internal fun isEntry(name: String): Boolean =
    name.isNotBlank() && name !in setOf(".", "..", "task.json", "task.tmp", "resume", "segments", "ranges", "ranges.tmp") &&
        !name.endsWith(".part") && '/' !in name && '\\' !in name && !isHlsPart(name) && !isHlsKey(name)

internal fun publicFolderName(task: DownloadTask): String {
    val title = task.title.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").trim('.', ' ')
        .take(56).trimEnd { it.isHighSurrogate() }.ifEmpty { "视频" }
    return "$title [${task.id}]"
}

/** 仅处理任务独占目录中下载器生成的文件；用户添加的其它文件和子目录原样保留。 */
internal fun deletePublicMedia(folder: File, entry: String, privatePlaylist: Boolean = false): Boolean {
    if (!folder.exists()) return true
    val files = folder.listFiles() ?: return false
    for (file in files) {
        if (!file.isFile) continue
        val name = file.name
        if ((!privatePlaylist && name == entry) || name in setOf("video.part", DownloadRanges.RANGE_PART, "chunk.part", "index.m3u8.part") ||
            isHlsPart(name.removeSuffix(".part"))) {
            if (!file.delete()) return false
        }
    }
    return folder.list()?.isNotEmpty() == true || folder.delete()
}

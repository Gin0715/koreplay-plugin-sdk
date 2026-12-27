package com.github.tvbox.osc.mobile.ext.videodownload

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** 自动任务只保存剧集键，手动直链仅保留白名单内的非敏感请求头。 */
internal class DownloadStore(private val root: File) {
    fun directory(id: String): File {
        require(UUID.fromString(id).toString() == id) { "下载任务 id 无效" }
        return File(root, id)
    }

    fun save(task: DownloadTask) {
        val dir = directory(task.id)
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("无法创建下载任务目录")
        val json = JSONObject().apply {
            put("title", task.title)
            val key = task.episode
            if (key != null) {
                put("episodeKey", JSONObject().apply {
                    put("api", key.api)
                    put("source", key.source)
                    put("vod", key.vod)
                    put("flag", key.flag)
                    put("episode", key.episode)
                    put("quality", key.quality)
                })
                put("qualityIndex", task.qualityIndex)
            } else {
                put("source", task.source.raw)
                put("headers", JSONObject().apply {
                    task.headers.filterKeys { it.lowercase() in persistedHeaders }.forEach { (name, value) -> put(name, value) }
                })
            }
            put("tree", task.tree)
            put("storage", task.storage.name)
            put("created", task.created)
            put("status", task.status.name)
            put("bytes", task.bytes)
            put("total", task.total)
            if (task.fraction == null) put("fraction", JSONObject.NULL) else put("fraction", task.fraction)
            put("entry", task.entry)
            if (task.publishedEntryUri == null) put("publishedEntryUri", JSONObject.NULL) else put("publishedEntryUri", task.publishedEntryUri)
            if (task.publishedDirectoryUri == null) put("publishedDirectoryUri", JSONObject.NULL) else put("publishedDirectoryUri", task.publishedDirectoryUri)
            if (task.message == null) put("message", JSONObject.NULL) else put("message", task.message)
        }
        val temp = File(dir, "task.tmp")
        temp.writeText(json.toString())
        Files.move(temp.toPath(), File(dir, "task.json").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun load(mediaDirectory: (DownloadTask) -> File): List<DownloadTask> {
        if (!root.exists()) return emptyList()
        return root.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { dir ->
            runCatching {
                val id = UUID.fromString(dir.name).toString()
                val json = JSONObject(File(dir, "task.json").readText())
                require(id == dir.name)
                val key = json.optJSONObject("episodeKey")?.let {
                    EpisodeKey(it.getString("api"), it.getString("source"), it.getString("vod"),
                        it.getString("flag"), it.getString("episode"), it.getString("quality"))
                }
                val source = if (key == null) classifyVideoSource(json.getString("source"))
                    else VideoSource("", VideoSourceType.EPISODE)
                val headers = json.optJSONObject("headers")?.let { obj ->
                    obj.keys().asSequence().associateWith { key -> obj.optString(key) }
                }.orEmpty()
                val status = runCatching { DownloadStatus.valueOf(json.optString("status", DownloadStatus.PAUSED.name)) }
                    .getOrDefault(DownloadStatus.PAUSED)
                val storage = runCatching { StorageMode.valueOf(json.optString("storage", StorageMode.PRIVATE.name)) }
                    .getOrDefault(StorageMode.PRIVATE)
                val task = DownloadTask(
                    id = id,
                    title = json.optString("title", "未命名视频"),
                    source = source,
                    headers = headers,
                    episode = key,
                    qualityIndex = json.optInt("qualityIndex"),
                    storage = storage,
                    tree = json.optString("tree").takeIf { it.isNotBlank() },
                    created = json.optLong("created", dir.lastModified()),
                    status = status,
                    bytes = maxOf(json.optLong("bytes", 0), 0),
                    total = json.optLong("total", -1),
                    fraction = if (json.isNull("fraction")) null else json.optDouble("fraction", Double.NaN).takeUnless { it.isNaN() }?.toFloat(),
                    entry = json.optString("entry", ""),
                    publishedEntryUri = if (json.isNull("publishedEntryUri")) null else json.getString("publishedEntryUri"),
                    publishedDirectoryUri = if (json.isNull("publishedDirectoryUri")) null else json.getString("publishedDirectoryUri"),
                    message = if (json.isNull("message")) null else json.getString("message"),
                )
                val workspace = mediaDirectory(task)
                val partial = File(workspace, "video.part").length()
                val missingDone = task.status == DownloadStatus.DONE && !mediaPresent(workspace, task.entry)
                task.copy(
                    status = when {
                        missingDone -> DownloadStatus.FAILED
                        task.status in setOf(DownloadStatus.WAITING_DIRECTORY, DownloadStatus.QUEUED,
                            DownloadStatus.RESOLVING, DownloadStatus.DOWNLOADING) -> DownloadStatus.PAUSED
                        else -> task.status
                    },
                    bytes = maxOf(task.bytes, partial),
                    entry = if (missingDone) "" else task.entry,
                    message = if (missingDone) "文件已丢失，请重新下载" else task.message,
                )
            }.getOrNull()
        }.sortedBy { it.created }
    }

    // 仅检查本下载器生成的本地分片，不把外部清单中的任意路径拿来读盘。
    private fun mediaPresent(directory: File, entry: String): Boolean {
        if (!isEntry(entry)) return false
        val file = File(directory, entry)
        if (!file.isFile || file.length() == 0L) return false
        if (!entry.endsWith(".m3u8", true)) return true
        return runCatching {
            val present = directory.list()?.toSet().orEmpty()
            file.useLines { lines ->
                lines.all { line ->
                    val name = when {
                        line.startsWith("#EXT-X-MAP:URI=") -> line.substringAfter('"').substringBefore('"')
                        line.startsWith('#') || line.isBlank() -> return@all true
                        else -> line
                    }
                    isHlsPart(name) && name in present
                }
            }
        }.getOrDefault(false)
    }

    fun delete(id: String): Boolean = runCatching { directory(id).deleteRecursively() }.getOrDefault(false)

    private companion object {
        val persistedHeaders = setOf("user-agent", "referer", "origin", "accept", "accept-language")
    }
}

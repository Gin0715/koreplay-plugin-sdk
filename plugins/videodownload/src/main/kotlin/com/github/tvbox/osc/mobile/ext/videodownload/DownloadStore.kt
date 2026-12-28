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
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IllegalStateException("无法创建下载任务目录")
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
            if (task.privatePlaylist) put("privatePlaylist", true)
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
                    privatePlaylist = json.optBoolean("privatePlaylist", false),
                    publishedEntryUri = if (json.isNull("publishedEntryUri")) null else json.getString("publishedEntryUri"),
                    publishedDirectoryUri = if (json.isNull("publishedDirectoryUri")) null else json.getString("publishedDirectoryUri"),
                    message = if (json.isNull("message")) null else json.getString("message"),
                )
                val workspace = mediaDirectory(task)
                val partial = File(workspace, "video.part").length()
                val missingDone = task.status == DownloadStatus.DONE && playableFile(task, workspace) == null
                task.copy(
                    status = when {
                        missingDone -> DownloadStatus.FAILED
                        task.status in setOf(DownloadStatus.WAITING_DIRECTORY, DownloadStatus.QUEUED,
                            DownloadStatus.RESOLVING, DownloadStatus.DOWNLOADING) -> DownloadStatus.PAUSED
                        else -> task.status
                    },
                    bytes = maxOf(task.bytes, partial),
                    message = if (missingDone) "文件已丢失，请重新下载" else task.message,
                )
            }.getOrNull()
        }.sortedBy { it.created }
    }

    fun playableFile(task: DownloadTask, media: File): File? = runCatching {
        if (!isEntry(task.entry)) return null
        val hls = task.entry.endsWith(".m3u8", true)
        if (task.privatePlaylist && (!hls || task.storage != StorageMode.PUBLIC)) return null
        val workspace = directory(task.id)
        val file = task.entryFile(media, workspace)
        if (!file.isFile || file.length() == 0L) return null
        if (hls && !validPlaylist(file, media, workspace, task)) return null
        file
    }.getOrNull()

    // 只从任务目录和生成的文件名构造路径，绝不跟随外部清单中的地址。
    private fun validPlaylist(file: File, media: File, workspace: File, task: DownloadTask): Boolean {
        val base = if (task.privatePlaylist) publicPartBase(media) else ""
        var segments = 0
        var hasKey = false
        var encrypted = false
        var ended = false
        file.bufferedReader().use { reader ->
            if (reader.readLine() != "#EXTM3U") return false
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                if (ended) return false
                when {
                    line == "#EXT-X-ENDLIST" -> ended = true
                    line == "#EXT-X-KEY:METHOD=NONE" -> encrypted = false
                    line.startsWith("#EXT-X-KEY:") -> {
                        if (!task.privatePlaylist && task.storage != StorageMode.PRIVATE) return false
                        val name = localKey.matchEntire(line)?.groupValues?.get(1) ?: return false
                        val key = File(workspace, name)
                        if (!key.isFile || key.length() != 16L) return false
                        hasKey = true
                        encrypted = true
                    }
                    line.startsWith("#EXT-X-MAP:") || !line.startsWith('#') -> {
                        val init = line.startsWith('#')
                        val ref = if (init) localMap.matchEntire(line)?.groupValues?.get(1) ?: return false else line
                        val name = ref.substringAfterLast('/')
                        if (!isHlsPart(name) || init != name.startsWith("init")) return false
                        if (ref != base + name) return false
                        val part = File(media, name)
                        val size = part.length()
                        if (size == 0L || (encrypted && size % 16L != 0L) || !part.isFile) return false
                        if (!init) segments++
                    }
                    !localTag.matches(line) -> return false
                }
            }
        }
        return ended && segments > 0 && (!task.privatePlaylist || hasKey)
    }

    fun delete(id: String): Boolean = runCatching { directory(id).deleteRecursively() }.getOrDefault(false)

    private companion object {
        val localKey = Regex("""#EXT-X-KEY:METHOD=AES-128,URI="(key[0-9]+\.bin)"(?:,IV=0[xX][0-9a-fA-F]{1,32})?""")
        val localMap = Regex("#EXT-X-MAP:URI=\"([^\"]+)\"")
        val localTag = Regex(
            """#EXT(?:INF:[^,]+,|-X-(?:(?:VERSION|TARGETDURATION|MEDIA-SEQUENCE|DISCONTINUITY-SEQUENCE):\s*[0-9.]+""" +
                """|PLAYLIST-TYPE:\s*(?:VOD|EVENT)|DISCONTINUITY|INDEPENDENT-SEGMENTS))""",
        )
        val persistedHeaders = setOf("user-agent", "referer", "origin", "accept", "accept-language")
    }
}

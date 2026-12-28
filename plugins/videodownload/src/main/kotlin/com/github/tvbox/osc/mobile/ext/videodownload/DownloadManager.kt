package com.github.tvbox.osc.mobile.ext.videodownload

import android.content.Context
import android.net.Uri
import android.widget.Toast
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 状态在主线程修改，索引按提交顺序写入，传输不持有 Activity 或详情页。 */
internal class DownloadManager private constructor(context: Context) {
    private val app = context.applicationContext
    val storage = DownloadStorage(app)
    private val store = DownloadStore(storage.workspaceRoot())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val indexIO = Dispatchers.IO.limitedParallelism(1)
    private val rows = MutableStateFlow<List<DownloadTask>>(emptyList())
    private val fileState = MutableStateFlow<List<LocalVideoFile>>(emptyList())
    private val picker = MutableStateFlow(false)
    private val ready = MutableStateFlow(false)
    val tasks = rows.asStateFlow()
    val files = fileState.asStateFlow()
    val pickerRequested = picker.asStateFlow()
    val loaded = ready.asStateFlow()

    private val queue = DownloadQueue(scope, { rows.value }, { storage.limit.value }) { download(it) }
    private val immediate = linkedMapOf<String, MediaRequest>()
    private var refresh: Job? = null

    private val loading = scope.launch {
        rows.value = withContext(indexIO) { store.load(storage::mediaDirectory) }
        ready.value = true
        refreshFiles()
    }

    fun enqueue(selection: EpisodeSelection, selected: Set<Int>, playing: MediaRequest?) {
        scope.launch {
            loading.join()
            val batch = selection.plan(selected, rows.value)
            if (batch.isEmpty()) {
                notify("该剧集已在下载列表中")
                return@launch
            }
            // 仅立即执行的本集复用换解析后的播放请求。排队和重试都重新向站源取址。
            if (playing != null && selection.playing in selected &&
                batch.first().episode == selection.choices.getOrNull(selection.playing)?.key) {
                immediate[batch.first().id] = playing
            }
            add(batch)
            notify("已加入 ${batch.size} 个下载任务")
        }
    }

    fun enqueueLines(title: String, sources: String, headers: Map<String, String>) {
        val lines = sources.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        scope.launch {
            loading.join()
            add(lines.mapIndexed { index, raw ->
                val source = classifyVideoSource(raw)
                val accepted = source.type == VideoSourceType.HTTP || source.type == VideoSourceType.HLS
                DownloadTask(
                    UUID.randomUUID().toString(),
                    (if (index == 0) title else "$title · 第${index + 1}项").ifBlank { "未命名视频" },
                    source, headers,
                    status = if (accepted) DownloadStatus.QUEUED else DownloadStatus.UNSUPPORTED,
                    message = source.message,
                )
            })
        }
    }

    private fun add(batch: List<DownloadTask>) {
        val mode = storage.mode.value
        val tree = storage.systemTree()?.toString().takeIf { mode == StorageMode.SYSTEM }
        val added = batch.map {
            val wait = it.active && mode == StorageMode.SYSTEM && tree == null
            it.copy(storage = mode, tree = tree, status = if (wait) DownloadStatus.WAITING_DIRECTORY else it.status)
        }
        rows.value += added
        added.forEach(::persist)
        if (added.any { it.status == DownloadStatus.WAITING_DIRECTORY }) {
            added.forEach { immediate.remove(it.id) }
            requestDirectoryChange()
            notify("请在下载管理中选择保存目录")
        }
        queue.start()
        added.forEach { if (queue.job(it.id) == null) immediate.remove(it.id) }
    }

    fun pause(id: String) {
        val task = find(id)?.takeIf { it.active } ?: return
        immediate.remove(id)
        update(task.copy(status = DownloadStatus.PAUSED))
        queue.cancel(id)
    }

    fun resume(id: String) {
        val task = find(id) ?: return
        if (task.status !in setOf(DownloadStatus.PAUSED, DownloadStatus.FAILED, DownloadStatus.CANCELLED)) return
        val tree = task.tree ?: storage.systemTree()?.toString().takeIf { task.storage == StorageMode.SYSTEM }
        if (task.storage == StorageMode.SYSTEM && tree == null) {
            update(task.copy(status = DownloadStatus.WAITING_DIRECTORY))
            requestDirectoryChange()
            return
        }
        update(task.copy(status = DownloadStatus.QUEUED, message = null, tree = tree))
        queue.start()
    }

    fun remove(id: String) {
        val task = find(id) ?: return
        val job = queue.job(id)
        pause(id)
        rows.value = rows.value.filterNot { it.id == id }
        scope.launch {
            job?.join()
            val removed = withContext(indexIO) {
                val published = storage.deletePublished(task)
                store.delete(id) && published
            }
            if (!removed) notify("部分文件未能删除，请检查目录权限")
            refreshFiles()
        }
    }

    fun requestDirectoryChange() { picker.value = true }
    fun beginPicker(): Boolean = picker.compareAndSet(true, false)

    fun targetSelected(uri: Uri?, flags: Int, error: String? = null) {
        if (uri == null) {
            error?.let(::notify)
            return
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { storage.chooseSystemDirectory(uri, flags) }
                rows.value.filter { it.status == DownloadStatus.WAITING_DIRECTORY }.forEach {
                    update(it.copy(status = DownloadStatus.QUEUED, tree = uri.toString(), message = null))
                }
                refreshFiles()
                queue.start()
            } catch (_: Exception) {
                notify("无法保存下载目录，请检查读写权限")
            }
        }
    }

    fun setDownloadLimit(count: Int) {
        storage.setLimit(count)
        queue.start()
    }

    fun setStorageMode(mode: StorageMode) {
        if (mode == StorageMode.SYSTEM && storage.location.value == null) {
            requestDirectoryChange()
            return
        }
        storage.setMode(mode)
        refreshFiles()
    }

    fun refreshFiles() {
        refresh?.cancel()
        val snapshot = rows.value
        refresh = scope.launch {
            fileState.value = withContext(Dispatchers.IO) {
                runCatching { storage.listFiles(snapshot) }.getOrDefault(emptyList())
            }
        }
    }

    fun delete(file: LocalVideoFile) {
        file.taskId?.let { remove(it); return }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { storage.delete(file) }
                refreshFiles()
            } catch (_: Exception) { notify("无法删除文件") }
        }
    }

    fun rename(file: LocalVideoFile, name: String) {
        scope.launch {
            try {
                val renamed = withContext(indexIO) { storage.rename(file, name) }
                file.taskId?.let(::find)?.let {
                    if (it.entry == file.name) update(it.copy(entry = renamed.name))
                }
                refreshFiles()
            } catch (_: Exception) { notify("无法重命名，请保留扩展名并检查目录权限") }
        }
    }

    fun play(id: String, open: (Uri) -> Unit) {
        val task = find(id)?.takeIf { it.status == DownloadStatus.DONE } ?: return
        scope.launch {
            val entry = withContext(Dispatchers.IO) { store.playableFile(task, storage.mediaDirectory(task)) }
            if (find(id) != task) return@launch
            if (entry != null) open(Uri.fromFile(entry)) else {
                val message = "文件已丢失或损坏，请重新下载"
                update(task.copy(status = DownloadStatus.FAILED, message = message))
                notify(message)
                refreshFiles()
            }
        }
    }

    private fun find(id: String) = rows.value.firstOrNull { it.id == id }

    private fun update(task: DownloadTask, save: Boolean = true) {
        if (find(task.id) == null) return
        rows.value = rows.value.map { if (it.id == task.id) task else it }
        if (save) persist(task)
    }

    private fun persist(task: DownloadTask) {
        scope.launch {
            try {
                withContext(indexIO) { store.save(task) }
            } catch (_: Exception) {
                if (find(task.id) != null) notify("下载记录无法保存，请检查存储空间")
            }
        }
    }

    private fun notify(message: String) = Toast.makeText(app, message, Toast.LENGTH_SHORT).show()

    private suspend fun download(task: DownloadTask) {
        update(task.copy(status = DownloadStatus.RESOLVING), save = false)
        try {
            val cached = immediate.remove(task.id)
            val folder = storage.mediaDirectory(task)
            val name = if (task.storage == StorageMode.PUBLIC) "video.mp4"
                else suggestedVideoName(task.title, task.source)
            var retry = 0
            val saved = task.transferWithRetry(cached, onRetry = { wait ->
                queue.track(task.id, null)
                retry++
                val message = "等待 ${(wait + 999) / 1000} 秒后第 ${retry} 次重试"
                find(task.id)?.let { update(it.copy(status = DownloadStatus.RESOLVING, message = message), save = false) }
                kotlinx.coroutines.delay(wait)
            }) { request ->
                val running = (find(task.id) ?: task).copy(status = DownloadStatus.DOWNLOADING, message = null)
                update(running, save = false)
                lateinit var transfer: DownloadTransfer
                transfer = DownloadTransfer(folder, request.headers, name, store.directory(task.id), task.storage,
                    refreshable = task.episode != null, parallelism = (12 / storage.limit.value).coerceIn(2, 4)) { value ->
                    scope.launch {
                        if (queue.isCurrent(task.id, transfer) && find(task.id)?.status == DownloadStatus.DOWNLOADING) {
                            update(running.copy(bytes = value.bytes, total = value.total, fraction = value.fraction), save = false)
                        }
                    }
                }
                queue.track(task.id, transfer)
                withContext(Dispatchers.IO) { transfer.download(request.url) }
            }
            val done = task.copy(status = DownloadStatus.DONE, entry = saved.name, bytes = saved.bytes,
                total = saved.bytes, fraction = 1f, privatePlaylist = saved.privatePlaylist, message = null)
            val published = if (task.storage == StorageMode.SYSTEM) {
                withContext(Dispatchers.IO) { storage.publish(done, folder) }
            } else null
            update(done.copy(publishedEntryUri = published?.entryUri, publishedDirectoryUri = published?.directoryUri))
            refreshFiles()
        } catch (failure: Exception) {
            // 主动暂停/删除时不可让旧任务的异常覆盖新状态。站源自身超时仍记为失败。
            currentCoroutineContext().ensureActive()
            val latest = find(task.id) ?: return
            if (latest.status != DownloadStatus.RESOLVING && latest.status != DownloadStatus.DOWNLOADING) return
            // 底层错误可能含签名地址，禁止直接写入界面、日志或记录。
            val message = when (failure) {
                is DownloadError -> failure.message
                is java.net.SocketTimeoutException -> "连接超时，请重试或换线路"
                is java.net.UnknownHostException, is java.net.ConnectException -> "无法连接下载服务器，请检查网络"
                is java.io.FileNotFoundException, is java.nio.file.FileSystemException -> "无法读写下载目录，请检查存储权限和空间"
                is java.io.IOException -> "传输中断，请检查网络后继续"
                else -> "下载失败，请重试或换线路"
            }
            update(latest.copy(status = DownloadStatus.FAILED, message = message))
        }
    }

    companion object {
        @Volatile private var instance: DownloadManager? = null
        fun shared(context: Context): DownloadManager = instance ?: synchronized(this) {
            instance ?: DownloadManager(context).also { instance = it }
        }
    }
}

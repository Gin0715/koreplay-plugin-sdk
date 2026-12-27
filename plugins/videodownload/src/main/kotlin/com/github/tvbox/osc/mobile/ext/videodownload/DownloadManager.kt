package com.github.tvbox.osc.mobile.ext.videodownload

import android.content.Context
import android.net.Uri
import android.widget.Toast
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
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

    private var draining = false
    private var currentId: String? = null
    private var current: Job? = null
    private var activeTransfer: DownloadTransfer? = null
    private var immediate: Pair<String, MediaRequest>? = null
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
            if (playing != null && !draining && selection.playing in selected &&
                batch.first().episode == selection.choices.getOrNull(selection.playing)?.key) {
                immediate = batch.first().id to playing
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
            immediate = null
            requestDirectoryChange()
            notify("请在下载管理中选择保存目录")
        }
        start()
    }

    fun pause(id: String) {
        val task = find(id)?.takeIf { it.active } ?: return
        if (immediate?.first == id) immediate = null
        update(task.copy(status = DownloadStatus.PAUSED))
        if (currentId == id) {
            activeTransfer?.cancel()
            current?.cancel()
        }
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
        start()
    }

    fun remove(id: String) {
        val task = find(id) ?: return
        val job = current.takeIf { currentId == id }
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
                start()
            } catch (_: Exception) {
                notify("无法保存下载目录，请检查读写权限")
            }
        }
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

    fun playUri(task: DownloadTask): Uri? {
        if (task.status != DownloadStatus.DONE || !isEntry(task.entry)) return null
        val entry = File(storage.mediaDirectory(task), task.entry)
        if (entry.isFile && entry.length() > 0) return Uri.fromFile(entry)
        update(task.copy(status = DownloadStatus.FAILED, message = "文件已丢失，请重新下载", entry = ""))
        refreshFiles()
        return null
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

    private fun start() {
        if (draining || rows.value.none { it.status == DownloadStatus.QUEUED }) return
        draining = true
        val startService = VideoDownloadApi.start
        if (startService != null) startService(app, { progress -> drain(progress) }, ::stop)
        else scope.launch { drain { _, _, _ -> } } // 旧 SDK 调试宿主仅能在进程内运行手动任务。
    }

    private fun stop(reason: String) {
        draining = false
        immediate = null
        rows.value.filter { it.active && it.status != DownloadStatus.WAITING_DIRECTORY }.forEach {
            pause(it.id)
            update(it.copy(status = DownloadStatus.FAILED, message = reason))
        }
    }

    private suspend fun drain(progress: VideoProgress) = coroutineScope {
        try {
            while (true) {
                ensureActive()
                val task = rows.value.firstOrNull { it.status == DownloadStatus.QUEUED } ?: break
                currentId = task.id
                current = launch { download(task, progress) }
                current?.join()
                activeTransfer = null
                current = null
                currentId = null
            }
        } finally {
            activeTransfer?.cancel()
            activeTransfer = null
            currentId = null
            current = null
            draining = false
        }
    }

    private suspend fun download(task: DownloadTask, progress: VideoProgress) {
        update(task.copy(status = DownloadStatus.RESOLVING), save = false)
        progress(task.label, "正在解析", null)
        try {
            val cached = immediate?.takeIf { it.first == task.id }?.second
            immediate = null
            val request = task.resolveMedia(cached)
            currentCoroutineContext().ensureActive()
            val running = task.copy(status = DownloadStatus.DOWNLOADING)
            update(running, save = false)
            val folder = storage.mediaDirectory(task)
            val name = if (task.storage == StorageMode.PUBLIC) "video.mp4"
                else suggestedVideoName(task.title, task.source)
            val transfer = DownloadTransfer(folder, request.headers, name, store.directory(task.id)) { value ->
                scope.launch {
                    if (currentId == task.id && find(task.id)?.status == DownloadStatus.DOWNLOADING) {
                        update(running.copy(bytes = value.bytes, total = value.total, fraction = value.fraction), save = false)
                        progress(task.label, "下载中", value.fraction)
                    }
                }
            }
            activeTransfer = transfer
            val saved = withContext(Dispatchers.IO) { transfer.download(request.url) }
            val done = task.copy(status = DownloadStatus.DONE, entry = saved.name, bytes = saved.bytes,
                total = saved.bytes, fraction = 1f, message = null)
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
            update(latest.copy(status = DownloadStatus.FAILED,
                message = (failure as? DownloadError)?.message ?: "请检查网络、站源或存储空间后重试"))
        }
    }

    companion object {
        @Volatile private var instance: DownloadManager? = null
        fun shared(context: Context): DownloadManager = instance ?: synchronized(this) {
            instance ?: DownloadManager(context).also { instance = it }
        }
    }
}

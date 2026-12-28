package com.github.tvbox.osc.mobile.ext.videodownload

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal data class StorageLocation(val mode: StorageMode, val label: String, val uri: Uri? = null)

internal class DownloadStorage(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences("videodownload.storage", Context.MODE_PRIVATE)
    private val modeState = MutableStateFlow(readMode())
    private val limitState = MutableStateFlow(prefs.getInt("parallelTasks", DEFAULT_DOWNLOADS).coerceIn(1, MAX_DOWNLOADS))
    val limit: StateFlow<Int> get() = limitState

    fun setLimit(count: Int) {
        val value = count.coerceIn(1, MAX_DOWNLOADS)
        prefs.edit().putInt("parallelTasks", value).apply()
        limitState.value = value
    }
    private val locationState = MutableStateFlow(readLocation())

    val mode: StateFlow<StorageMode> get() = modeState
    val location: StateFlow<StorageLocation?> get() = locationState

    fun workspaceRoot(): File = File(app.noBackupFilesDir, "videodownload-work").also { it.mkdirs() }

    fun mediaDirectory(task: DownloadTask): File = when (task.storage) {
        StorageMode.PUBLIC -> File(publicRoot(), publicFolderName(task))
        else -> File(workspaceRoot(), task.id)
    }

    fun setMode(value: StorageMode) {
        prefs.edit().putString(KEY_MODE, value.name).apply()
        modeState.value = value
    }

    fun chooseSystemDirectory(tree: Uri?, flags: Int): String? {
        if (tree == null || tree.scheme != ContentResolver.SCHEME_CONTENT || !DocumentsContract.isTreeUri(tree)) {
            throw IOException("请选择系统目录")
        }
        val persistedFlags = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        if (persistedFlags != 0) resolver.takePersistableUriPermission(tree, persistedFlags)
        val label = describeTree(tree)
        if (!prefs.edit().putString(KEY_MODE, StorageMode.SYSTEM.name).putString(KEY_TREE, tree.toString())
                .putString(KEY_LABEL, label).commit()) throw IOException("无法保存下载目录")
        modeState.value = StorageMode.SYSTEM
        locationState.value = StorageLocation(StorageMode.SYSTEM, label, tree)
        return label
    }

    /** 将任务工作区复制到系统目录。工作区仍保留，便于失败重试和插件内播放。 */
    suspend fun publish(task: DownloadTask, workspace: File): PublishedMedia? {
        if (task.storage != StorageMode.SYSTEM) return null
        val tree = task.tree?.let(Uri::parse) ?: throw DownloadError("请先选择系统下载目录")
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val folder = DocumentsContract.createDocument(resolver, root, Document.MIME_TYPE_DIR, publicFolderName(task))
            ?: throw DownloadError("无法在下载目录创建任务文件夹")
        val created = mutableListOf<Uri>()
        try {
            // 先复制分片，入口文件最后发布。任务记录和续传标记从不外发。
            val files = if (task.entry == "index.m3u8") workspace.listFiles().orEmpty()
                .filter { it.isFile && isHlsPart(it.name) } else emptyList()
            for (file in files + File(workspace, task.entry)) {
                currentCoroutineContext().ensureActive()
                val uri = DocumentsContract.createDocument(resolver, folder, mimeFor(file.name), file.name)
                    ?: throw DownloadError("无法创建系统下载文件")
                created += uri
                resolver.openOutputStream(uri, "w")?.use { output ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                } ?: throw DownloadError("无法写入系统下载文件")
            }
            return PublishedMedia(created.last().toString(), folder.toString())
        } catch (failure: Exception) {
            created.forEach { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            runCatching { deleteEmptyFolder(folder) }
            throw failure
        }
    }

    fun listFiles(tasks: List<DownloadTask>): List<LocalVideoFile> {
        val taskFiles = tasks.filter { it.status == DownloadStatus.DONE && isEntry(it.entry) }.mapNotNull { task ->
            val file = task.entryFile(mediaDirectory(task), File(workspaceRoot(), task.id))
            if (!file.isFile) null else LocalVideoFile(file.name, task.bytes, file.lastModified(), path = file.absolutePath, taskId = task.id, title = task.label)
        }
        val published = tasks.mapNotNullTo(hashSetOf()) { it.publishedEntryUri }
        val systemFiles = if (modeState.value == StorageMode.SYSTEM) {
            listSystemFiles().filterNot { it.uri.toString() in published }
        } else emptyList()
        return (taskFiles + systemFiles).distinctBy { it.uri?.toString() ?: it.path }.sortedByDescending { it.modified }
    }

    fun delete(file: LocalVideoFile) {
        if (file.path != null) {
            if (!File(file.path).delete()) throw IOException("无法删除文件")
            return
        }
        val uri = file.uri ?: throw IOException("文件地址已失效")
        if (!DocumentsContract.deleteDocument(resolver, uri)) throw IOException("无法删除文件")
    }

    fun rename(file: LocalVideoFile, requestedName: String): LocalVideoFile {
        val name = safeName(requestedName)
        if (file.path != null) {
            val source = File(file.path)
            val parent = source.parentFile ?: throw IOException("目录不存在")
            require(isEntry(name) && name.substringAfterLast('.') == source.extension) { "请保留文件扩展名" }
            if (name == source.name) return file
            val target = File(parent, uniqueName(name, parent.list().orEmpty().toSet()))
            if (!source.renameTo(target)) throw IOException("无法重命名文件")
            return file.copy(name = target.name, size = target.length(), modified = target.lastModified(), path = target.absolutePath)
        }
        val uri = file.uri ?: throw IOException("文件地址已失效")
        val renamed = DocumentsContract.renameDocument(resolver, uri, name) ?: throw IOException("无法重命名文件")
        return file.copy(name = name, uri = renamed)
    }

    fun deletePublished(task: DownloadTask): Boolean = runCatching {
        when (task.storage) {
            StorageMode.PRIVATE -> true
            StorageMode.PUBLIC -> deletePublicMedia(mediaDirectory(task), task.entry, task.privatePlaylist)
            StorageMode.SYSTEM -> {
                val directory = task.publishedDirectoryUri?.let(Uri::parse) ?: return true
                val entries = listChildren(directory, directory, recursive = false, includeParts = true)
                val owned = entries.filter {
                    it.uri.toString() == task.publishedEntryUri ||
                        (task.entry.endsWith(".m3u8") && isHlsPart(it.name))
                }
                val removed = owned.all { DocumentsContract.deleteDocument(resolver, it.uri!!) }
                deleteEmptyFolder(directory)
                removed
            }
        }
    }.getOrDefault(false)

    private fun deleteEmptyFolder(folder: Uri) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder))
        val empty = resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { !it.moveToFirst() } ?: false
        if (empty) DocumentsContract.deleteDocument(resolver, folder)
    }

    fun systemTree(): Uri? = prefs.getString(KEY_TREE, null)?.let(Uri::parse)

    private fun readMode(): StorageMode = runCatching {
        StorageMode.valueOf(prefs.getString(KEY_MODE, StorageMode.PRIVATE.name).orEmpty())
    }.getOrDefault(StorageMode.PRIVATE)

    private fun readLocation(): StorageLocation? {
        val tree = systemTree() ?: return null
        val label = prefs.getString(KEY_LABEL, null).orEmpty().ifBlank { DocumentsContract.getTreeDocumentId(tree) }
        return StorageLocation(StorageMode.SYSTEM, label, tree)
    }

    private fun listSystemFiles(): List<LocalVideoFile> {
        val tree = systemTree() ?: return emptyList()
        if (!DocumentsContract.isTreeUri(tree)) return emptyList()
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return listChildren(root, tree, recursive = true)
    }

    private fun listChildren(parent: Uri, tree: Uri, recursive: Boolean, includeParts: Boolean = false): List<LocalVideoFile> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val output = mutableListOf<LocalVideoFile>()
        resolver.query(children, columns, null, null, "${Document.COLUMN_LAST_MODIFIED} DESC")?.use { cursor ->
            val id = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val name = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
            val mime = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
            val size = cursor.getColumnIndexOrThrow(Document.COLUMN_SIZE)
            val modified = cursor.getColumnIndexOrThrow(Document.COLUMN_LAST_MODIFIED)
            while (cursor.moveToNext()) {
                val itemName = cursor.getString(name).orEmpty()
                val itemMime = cursor.getString(mime).orEmpty()
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(id))
                if (itemMime == Document.MIME_TYPE_DIR) {
                    if (recursive) output += listChildren(uri, tree, recursive = false)
                } else if (includeParts || (isEntry(itemName) &&
                    itemName.substringAfterLast('.', "").lowercase() in setOf("mp4", "mkv", "webm", "mov", "ts", "m4v", "m3u8"))) {
                    output += LocalVideoFile(itemName, if (cursor.isNull(size)) -1 else cursor.getLong(size),
                        if (cursor.isNull(modified)) 0 else cursor.getLong(modified), uri = uri)
                }
            }
        }
        return output
    }

    private fun describeTree(tree: Uri): String {
        val id = DocumentsContract.getTreeDocumentId(tree)
        val document = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return resolver.query(document, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.getString(1) != Document.MIME_TYPE_DIR) throw IOException("无法读取下载目录")
            cursor.getString(0).orEmpty().ifBlank { id }
        } ?: throw IOException("无法读取下载目录")
    }

    private fun safeName(value: String): String = value.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
        .replace(Regex("\\s+"), " ").trim().trim('.').ifBlank { "video.mp4" }.take(180)

    private fun uniqueName(requested: String, existing: Collection<String>): String {
        if (requested !in existing) return requested
        val base = requested.substringBeforeLast('.', requested)
        val extension = requested.substringAfterLast('.', "").takeIf { it != requested }.orEmpty()
        for (index in 2..9999) {
            val candidate = if (extension.isBlank()) "$base ($index)" else "$base ($index).$extension"
            if (candidate !in existing) return candidate
        }
        return "${System.currentTimeMillis()}_$requested"
    }

    private fun mimeFor(name: String): String = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
        ?: if (name.endsWith(".m3u8", true)) "application/vnd.apple.mpegurl" else "application/octet-stream"

    companion object {
        fun publicRoot() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Koreplay")

        private const val KEY_MODE = "mode"
        private const val KEY_TREE = "tree"
        private const val KEY_LABEL = "label"
    }
}

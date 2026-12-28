package com.github.tvbox.osc.mobile.ext.videodownload

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.widget.Toast
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.github.tvbox.osc.mobile.extension.DetailTabContext
import com.github.tvbox.osc.mobile.extension.LocalExtensionNavigator

@Composable
internal fun VideoDownloadScreen(manager: DownloadManager, bottomPadding: Dp = 0.dp, onBack: (() -> Unit)? = null) {
    rememberSystemDirectoryPicker(manager)
    val tasks by manager.tasks.collectAsState()
    val files by manager.files.collectAsState()
    val mode by manager.storage.mode.collectAsState()
    val limit by manager.storage.limit.collectAsState()
    val loaded by manager.loaded.collectAsState()
    var selected by rememberSaveable { mutableStateOf(0) }
    var renameTarget by remember { mutableStateOf<LocalVideoFile?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    LaunchedEffect(selected) { if (selected == 1) manager.refreshFiles() }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().then(if (onBack != null) Modifier.navigationBarsPadding() else Modifier)
                .padding(start = 16.dp, end = 16.dp, bottom = bottomPadding),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) TextButton(onClick = onBack) { Text("返回") }
                Column(Modifier.weight(1f)) {
                    Text("离线下载", style = MaterialTheme.typography.titleLarge)
                    Text("${mode.label} · 同时下载 $limit 项", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { manual = true }) { Icon(Icons.Rounded.Add, "添加直链") }
                IconButton(onClick = { showSettings = true }) { Icon(Icons.Rounded.Settings, "下载设置") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = selected == 0, onClick = { selected = 0 },
                    label = { Text("下载任务 (${tasks.size})") })
                FilterChip(selected = selected == 1, onClick = { selected = 1 },
                    label = { Text("本地文件 (${files.size})") })
            }
            when {
                !loaded -> androidx.compose.material3.CircularProgressIndicator()
                selected == 0 -> TaskList(tasks, manager)
                else -> FileList(files, manager, { renameTarget = it })
            }
        }
    }
    if (showSettings) DownloadStorageDialog(manager) { showSettings = false }
    if (manual) AlertDialog(
        onDismissRequest = { manual = false },
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 20.dp).widthIn(max = 720.dp).fillMaxWidth(),
        title = { Text("添加直链") },
        text = { ManualDownload(manager, "", "") { manual = false; selected = 0 } },
        confirmButton = { TextButton(onClick = { manual = false }) { Text("关闭") } },
    )
    renameTarget?.let { file ->
        var name by rememberSaveable(file.name) { mutableStateOf(file.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名文件") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("文件名") }) },
            confirmButton = {
                TextButton(enabled = name.trim().isNotBlank(), onClick = {
                    manager.rename(file, name.trim())
                    renameTarget = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun ConfirmDelete(label: String, dismiss: () -> Unit, remove: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("删除下载？") },
        text = { Text("将删除「$label」及对应的本地下载文件，无法恢复。") },
        confirmButton = { TextButton(onClick = { dismiss(); remove() }) { Text("删除") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
internal fun TaskList(tasks: List<DownloadTask>, manager: DownloadManager, close: () -> Unit = {}) {
    val context = LocalContext.current
    val navigator = LocalExtensionNavigator.current
    var deleting by remember { mutableStateOf<DownloadTask?>(null) }
    if (tasks.isEmpty()) {
        EmptyState("暂无下载任务", "在影片详情的「下载」页签选择剧集，或点右上角加号添加直链")
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(tasks, key = { it.id }) { task ->
            val status = when (task.status) {
                DownloadStatus.RESOLVING -> task.message ?: task.status.label()
                DownloadStatus.PAUSED -> if (task.bytes > 0)
                    "已暂停 · " + Formatter.formatShortFileSize(context, task.bytes) else task.status.label()
                DownloadStatus.DOWNLOADING -> Formatter.formatShortFileSize(context, task.bytes) +
                    if (task.total > 0) " / ${Formatter.formatShortFileSize(context, task.total)}"
                    else task.fraction?.let { " · ${(it * 100).toInt()}%" }.orEmpty()
                DownloadStatus.FAILED, DownloadStatus.UNSUPPORTED -> task.message ?: task.status.label()
                DownloadStatus.DONE -> "已完成 · ${Formatter.formatShortFileSize(context, task.bytes)}"
                else -> task.status.label()
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(task.label, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    Text(listOfNotNull(task.episode?.flag, task.episode?.quality, task.storage.label, status)
                        .filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                        color = if (task.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when {
                    task.status == DownloadStatus.DONE -> IconButton(onClick = {
                        manager.play(task.id) { uri ->
                            close()
                            navigator.openVod("push_fallback", pushFallbackVodId(task.label, uri.toString()), task.label, "")
                        }
                    }) { Icon(Icons.Rounded.PlayArrow, "播放下载") }
                    task.status == DownloadStatus.WAITING_DIRECTORY ->
                        IconButton(onClick = manager::requestDirectoryChange) { Icon(Icons.Rounded.Folder, "选择目录") }
                    task.active -> IconButton(onClick = { manager.pause(task.id) }) { Icon(Icons.Rounded.Pause, "暂停下载") }
                    task.status != DownloadStatus.UNSUPPORTED ->
                        IconButton(onClick = { manager.resume(task.id) }) { Icon(Icons.Rounded.Refresh, "继续或重试") }
                }
                IconButton(onClick = { deleting = task }) { Icon(Icons.Rounded.Delete, "删除任务") }
            }
            if (task.status == DownloadStatus.DOWNLOADING) {
                if (task.fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator({ task.fraction.coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
            }
            HorizontalDivider()
        }
    }
    deleting?.let { ConfirmDelete(it.label, { deleting = null }) { manager.remove(it.id) } }
}

@Composable
private fun FileList(files: List<LocalVideoFile>, manager: DownloadManager, rename: (LocalVideoFile) -> Unit) {
    val context = LocalContext.current
    val navigator = LocalExtensionNavigator.current
    var deleting by remember { mutableStateOf<LocalVideoFile?>(null) }
    deleting?.let { file -> ConfirmDelete(file.title, { deleting = null }) { manager.delete(file) } }
    if (files.isEmpty()) {
        EmptyState("暂无本地文件", "下载完成后，入口文件会出现在这里")
        return
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(files, key = { it.uri?.toString() ?: it.path ?: it.name }) { file ->
            var menu by remember(file.name, file.uri, file.path) { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(file.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(file.name.takeIf { it != file.title },
                        if (file.size >= 0) Formatter.formatShortFileSize(context, file.size) else "大小未知").joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = {
                    fun open(uri: Uri) {
                        navigator.openVod("push_fallback", pushFallbackVodId(file.title, uri.toString()), file.title, "")
                    }
                    when {
                        file.taskId != null -> manager.play(file.taskId) { open(it) }
                        file.uri != null -> open(file.uri)
                        else -> Toast.makeText(context, "文件地址已失效", Toast.LENGTH_SHORT).show()
                    }
                }) { Icon(Icons.Rounded.PlayArrow, "播放") }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "更多操作") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("重命名") }, onClick = { menu = false; rename(file) })
                        DropdownMenuItem(text = { Text("删除") }, onClick = {
                            menu = false
                            deleting = file
                        })
                    }
                }
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun EmptyState(title: String, message: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun rememberSystemDirectoryPicker(manager: DownloadManager) {
    val registry = LocalActivityResultRegistryOwner.current?.activityResultRegistry
    var launcher by remember(manager, registry) { mutableStateOf<ActivityResultLauncher<Intent>?>(null) }
    DisposableEffect(manager, registry) {
        val registered = registry?.register("videodownload-directory", ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data.takeIf { result.resultCode == Activity.RESULT_OK }
            manager.targetSelected(data?.data, data?.flags ?: 0, if (data == null) "已取消选择下载目录" else null)
        }
        launcher = registered
        onDispose { registered?.unregister(); launcher = null }
    }
    val requested by manager.pickerRequested.collectAsState()
    LaunchedEffect(manager, registry, requested) {
        if (requested && manager.beginPicker()) {
            val current = launcher
            if (current == null) manager.targetSelected(null, 0, "当前页面无法打开系统目录选择器")
            else current.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            ))
        }
    }
}

@Composable
internal fun DownloadDetailTab(context: DetailTabContext, manager: DownloadManager) {
    val navigator = LocalExtensionNavigator.current
    var retry by remember(context.showKey, context.sourceKey, context.vodId) { mutableStateOf(0) }
    val sourceKey = context.sourceKey?.trim().orEmpty()
    val state by produceState<DownloadDetailLoadState>(
        initialValue = DownloadDetailLoadState.Loading,
        context.showKey, sourceKey, context.vodId, retry,
    ) {
        value = DownloadDetailLoadState.Loading
        value = if (sourceKey.isBlank() || context.vodId.isBlank()) {
            DownloadDetailLoadState.Error("此详情没有关联可查询的站源")
        } else {
            try {
                DownloadDetailLoadState.Ready(
                    EpisodeSourceGateway.loadDetail(sourceKey, context.vodId, context.title),
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DownloadDetailLoadState.Error((failure as? DownloadError)?.message ?: "站源详情加载失败")
            }
        }
    }
    when (val current = state) {
        DownloadDetailLoadState.Loading ->
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator()
            }
        is DownloadDetailLoadState.Error ->
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("无法读取剧集", style = MaterialTheme.typography.titleMedium)
                Text(current.message, color = MaterialTheme.colorScheme.error)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { retry++ }) { Text("重试") }
                    TextButton(onClick = { navigator.openPage(PluginEntry.MANAGER_PAGE) }) { Text("打开下载管理") }
                }
            }
        is DownloadDetailLoadState.Ready -> OfficialEpisodePicker(current.detail, manager)
    }
}

private sealed interface DownloadDetailLoadState {
    data object Loading : DownloadDetailLoadState
    data class Ready(val detail: SourceEpisodeDetail) : DownloadDetailLoadState
    data class Error(val message: String) : DownloadDetailLoadState
}

@Composable
private fun ManualDownload(manager: DownloadManager, initialTitle: String, preset: String, close: () -> Unit) {
    var title by remember(initialTitle) { mutableStateOf(initialTitle) }
    var sources by remember(preset) { mutableStateOf(preset) }
    var headers by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(title, { title = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text("标题") }, singleLine = true)
        OutlinedTextField(sources, { sources = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text("视频地址，每行一个") }, minLines = 2, maxLines = 5)
        OutlinedTextField(headers, { headers = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text("请求头（可选）") }, minLines = 1, maxLines = 3)
        Button(enabled = sources.isNotBlank(), onClick = {
            manager.enqueueLines(title, sources, parseRequestHeaders(headers))
            close()
        }) { Text("加入下载") }
    }
}

package com.github.tvbox.osc.mobile.ext.videodownload

import android.os.Bundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun EpisodePickerScreen(data: Bundle, current: () -> Bundle?, close: () -> Unit) {
    val manager = DownloadManager.shared(LocalContext.current)
    val loaded by manager.loaded.collectAsState()
    val downloads by manager.tasks.collectAsState()
    val selection = remember(data) { data.selection() }
    val choices = selection.choices
    val keys = remember(choices) { choices.map { it.key } }
    var managing by remember(keys) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (managing) "离线下载" else "选择下载剧集", modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { managing = !managing }) {
                Text(if (managing) "返回选集" else "下载管理")
            }
        }
        if (managing) {
            TaskList(downloads, manager, close)
        } else if (!loaded) {
            CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
        } else {
            val line = keys.firstOrNull() ?: return@Column
            val known = remember(downloads) { downloads.associate { it.episode to it.status } }
            val available = remember(keys, known) { keys.indices.filterTo(mutableSetOf()) { keys[it] !in known } }
            var selected by remember(keys) {
                mutableStateOf(setOf(selection.playing).intersect(available))
            }
            val chosen = selected.intersect(available)
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    listOf(line.flag, line.quality.ifBlank { "默认画质" }).filter { it.isNotBlank() }.joinToString(" · "),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val all = chosen.size == available.size
                TextButton(enabled = available.isNotEmpty(), onClick = {
                    selected = if (all) emptySet() else available
                }) { Text(if (all && available.isNotEmpty()) "取消全选" else "全选") }
            }
            val indices = remember(keys, selection.reversed) {
                keys.indices.toList().let { if (selection.reversed) it.reversed() else it }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(90.dp), modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(indices, key = { it }) { index ->
                    val status = known[keys[index]]
                    val checked = index in chosen
                    Surface(
                        modifier = Modifier.clickable(enabled = status == null) {
                            selected = if (checked) chosen - index else chosen + index
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = when {
                            checked -> MaterialTheme.colorScheme.primary
                            status != null -> MaterialTheme.colorScheme.surfaceContainerLow
                            else -> MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    ) {
                        Column(Modifier.heightIn(min = 54.dp).padding(6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            Text(choices[index].name,
                                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (status != null) Text(status.label(), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Button(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                enabled = chosen.isNotEmpty(),
                onClick = {
                    val request = if (selection.playing in chosen) current()?.media() else null
                    manager.enqueue(selection, chosen, request)
                    managing = true
                },
            ) { Text(if (chosen.isEmpty()) "请选择剧集" else "下载选中的 ${chosen.size} 集") }
        }
    }
}

internal fun DownloadStatus.label() = when (this) {
    DownloadStatus.RESOLVING -> "解析中"
    DownloadStatus.QUEUED -> "等待中"
    DownloadStatus.DOWNLOADING -> "下载中"
    DownloadStatus.DONE -> "已完成"
    DownloadStatus.PAUSED, DownloadStatus.CANCELLED -> "已暂停"
    DownloadStatus.FAILED -> "下载失败"
    DownloadStatus.WAITING_DIRECTORY -> "等待目录"
    DownloadStatus.UNSUPPORTED -> "暂不支持"
}

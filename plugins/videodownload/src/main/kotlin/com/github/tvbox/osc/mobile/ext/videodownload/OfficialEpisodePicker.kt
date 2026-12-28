package com.github.tvbox.osc.mobile.ext.videodownload

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.tvbox.osc.mobile.extension.LocalExtensionNavigator

@Composable
internal fun OfficialEpisodePicker(detail: SourceEpisodeDetail, manager: DownloadManager) {
    val navigator = LocalExtensionNavigator.current
    val tasks by manager.tasks.collectAsState()
    val loaded by manager.loaded.collectAsState()
    var routeIndex by remember(detail) { mutableStateOf(0) }
    val route = detail.routes.getOrNull(routeIndex) ?: return
    val known = remember(tasks) { tasks.mapNotNull { it.episode }.toSet() }
    val available = remember(route, known) { route.choices.indices.filter { route.choices[it].key !in known } }
    var selected by remember(detail, routeIndex) { mutableStateOf(emptySet<Int>()) }
    val chosen = remember(selected, available) { selected.intersect(available.toSet()) }
    val selection = remember(detail, route) {
        EpisodeSelection(detail.title, route.choices, playing = -1, qualityIndex = 0, reversed = false)
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("从当前站源选择剧集", style = MaterialTheme.typography.titleMedium)
        if (detail.routes.size > 1) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                detail.routes.forEachIndexed { index, item ->
                    FilterChip(
                        selected = index == routeIndex,
                        onClick = { routeIndex = index },
                        label = { Text(item.flag, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                listOf(route.flag, "可选 ${available.size} 集").joinToString(" · "),
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(enabled = available.isNotEmpty(), onClick = {
                selected = if (chosen.size == available.size) emptySet() else available.toSet()
            }) { Text(if (chosen.size == available.size && available.isNotEmpty()) "取消全选" else "全选") }
        }
        if (loaded && available.size > 5) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (count in listOf(5, 10, 20)) {
                    if (count < available.size) {
                        FilterChip(selected = chosen == available.take(count).toSet(),
                            onClick = { selected = available.take(count).toSet() },
                            label = { Text("前 ${count} 集") })
                    }
                }
            }
        }
        if (!loaded) {
            Text("正在读取下载记录…", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(92.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 420.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(route.choices.indices.toList(), key = { it }) { index ->
                val choice = route.choices[index]
                val checked = index in chosen
                val alreadyKnown = choice.key in known
                Surface(
                    modifier = Modifier.clickable(enabled = !alreadyKnown) {
                        if (!alreadyKnown) selected = if (checked) chosen - index else chosen + index
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = when {
                        checked -> MaterialTheme.colorScheme.primary
                        alreadyKnown -> MaterialTheme.colorScheme.surfaceContainerLow
                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                ) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(choice.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (alreadyKnown) Text("已加入", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        Button(
            enabled = loaded && chosen.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                manager.enqueue(selection, chosen, null)
                selected = emptySet()
                navigator.openPage(PluginEntry.MANAGER_PAGE)
            },
        ) { Text(if (chosen.isEmpty()) "请选择剧集" else "下载选中的 ${chosen.size} 集") }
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

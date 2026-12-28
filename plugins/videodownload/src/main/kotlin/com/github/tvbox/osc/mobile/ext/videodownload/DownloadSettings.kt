package com.github.tvbox.osc.mobile.ext.videodownload

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
internal fun DownloadStorageDialog(manager: DownloadManager, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val selected by manager.storage.mode.collectAsState()
    val limit by manager.storage.limit.collectAsState()
    val location by manager.storage.location.collectAsState()
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        if (hasPublicStorageAccess(context)) {
            manager.setStorageMode(StorageMode.PUBLIC)
        } else {
            Toast.makeText(context, "未获得公共存储权限，保存位置保持不变", Toast.LENGTH_SHORT).show()
        }
    }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (hasPublicStorageAccess(context)) {
            manager.setStorageMode(StorageMode.PUBLIC)
        } else {
            Toast.makeText(context, "未获得公共存储权限，保存位置保持不变", Toast.LENGTH_SHORT).show()
        }
    }

    fun select(storage: StorageMode) {
        if (storage != StorageMode.PUBLIC || hasPublicStorageAccess(context)) {
            manager.setStorageMode(storage)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageLegacy()) {
            runCatching {
                settingsLauncher.launch(Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    android.net.Uri.parse("package:${context.packageName}"),
                ))
            }.recoverCatching {
                settingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }.onFailure {
                Toast.makeText(context, "无法打开文件访问权限设置", Toast.LENGTH_SHORT).show()
            }
        } else {
            permissionLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("下载设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("同时下载数 · $limit 个任务", style = MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (count in 1..MAX_DOWNLOADS) {
                        FilterChip(selected = limit == count, onClick = { manager.setDownloadLimit(count) },
                            label = { Text(count.toString()) })
                    }
                }
                Text("调低上限不会中断正在下载的任务。网盘频繁限速时可调至 1 至 2 个。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("保存位置", style = MaterialTheme.typography.titleSmall)
                Text(
                    "只影响新任务。标准 AES-128 HLS 可选私有或公共目录。选择公共目录时，加密分片保存在公共目录，播放清单和密钥保留在应用内。卸载后将无法播放。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DownloadStorageChoice(
                    selected = selected == StorageMode.PRIVATE,
                    title = "应用私有存储",
                    subtitle = "仅本应用可见，卸载应用时一并删除",
                    onClick = { select(StorageMode.PRIVATE) },
                )
                DownloadStorageChoice(
                    selected = selected == StorageMode.PUBLIC,
                    title = "公共目录保存",
                    subtitle = DownloadStorage.publicRoot().absolutePath,
                    onClick = { select(StorageMode.PUBLIC) },
                )
                DownloadStorageChoice(
                    selected = selected == StorageMode.SYSTEM,
                    title = "自选目录",
                    subtitle = location?.label ?: "通过系统文件选择器指定目录",
                    onClick = { select(StorageMode.SYSTEM) },
                )
                if (location != null) TextButton(onClick = manager::requestDirectoryChange) { Text("修改自选目录") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

private fun hasPublicStorageAccess(context: android.content.Context): Boolean {
    val legacy = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager() || (Environment.isExternalStorageLegacy() && legacy)
    } else {
        legacy
    }
}

@Composable
private fun DownloadStorageChoice(
    selected: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selected) Icon(Icons.Rounded.Check, "已选择", tint = MaterialTheme.colorScheme.primary)
            else Spacer(Modifier.size(24.dp))
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

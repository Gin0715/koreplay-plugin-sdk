package com.github.tvbox.osc.mobile.ext.videodownload

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.ui.graphics.Color
import com.github.tvbox.osc.mobile.extension.DetailTab
import com.github.tvbox.osc.mobile.extension.ExtensionPage
import com.github.tvbox.osc.mobile.extension.ExtensionRegistry
import com.github.tvbox.osc.mobile.extension.MobileExtension
import com.github.tvbox.osc.mobile.extension.NavTab
import com.github.tvbox.osc.mobile.extension.SettingsEntry
import androidx.compose.ui.platform.LocalContext

class PluginEntry : MobileExtension {
    override fun register(registry: ExtensionRegistry) {
        registry.page(ExtensionPage(MANAGER_PAGE, wallpaper = false) { onBack ->
            val manager = DownloadManager.shared(LocalContext.current)
            VideoDownloadScreen(manager, onBack = onBack)
        })
        registry.settingsEntry(SettingsEntry(
            id = "videodownload.settings",
            group = "服务与存储",
            title = "离线下载",
            icon = Icons.Rounded.Download,
            iconColor = Color(0xff2563eb),
            order = 20,
            value = { "选集下载与本地播放" },
            onClick = { it.openPage(MANAGER_PAGE) },
        ))
        registry.navTab(NavTab(
            id = "videodownload.tab",
            label = "下载",
            icon = Icons.Rounded.Download,
            activeIcon = Icons.Rounded.VideoLibrary,
            order = 70,
        ) { bottomPadding ->
            VideoDownloadScreen(DownloadManager.shared(LocalContext.current), bottomPadding)
        })
        registry.detailTab(DetailTab("videodownload.detail", "下载", 60) { context ->
            DownloadDetailTab(context, DownloadManager.shared(LocalContext.current))
        })
    }

    /** 可选的 V1 宿主入口；未提供站源解析能力时仍可通过原 SDK 管理手动直链。 */
    fun registerVideoDownloadsV1(register: RegisterDownloads) {
        register(
            "videodownload.detail",
            VideoDownloadApi::connect,
            { data, current, close -> EpisodePickerScreen(data, current, close) },
            { context, data, current ->
                val selection = data.selection()
                DownloadManager.shared(context).enqueue(selection, setOf(selection.playing), current?.media())
            },
        )
    }

    companion object {
        const val MANAGER_PAGE = "videodownload.manager"
    }
}

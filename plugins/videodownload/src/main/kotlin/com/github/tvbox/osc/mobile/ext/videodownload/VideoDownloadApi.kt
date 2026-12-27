package com.github.tvbox.osc.mobile.ext.videodownload

import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.Composable

// V1 只跨模块传递 Android / Kotlin 公共类型。仅在用户选择下载时读取当前播放请求。
internal typealias ResolveVideo = suspend (Bundle) -> Bundle
internal typealias VideoProgress = (String, String, Float?) -> Unit
internal typealias StartQueue = (Context, suspend (VideoProgress) -> Unit, (String) -> Unit) -> Unit
internal typealias ConnectDownloads = (ResolveVideo, StartQueue) -> Unit
internal typealias EpisodePicker = @Composable (Bundle, () -> Bundle?, () -> Unit) -> Unit
internal typealias QuickDownload = (Context, Bundle, Bundle?) -> Unit
internal typealias RegisterDownloads = (String, ConnectDownloads, EpisodePicker, QuickDownload) -> Unit

internal object VideoDownloadApi {
    var resolve: ResolveVideo? = null
        private set
    var start: StartQueue? = null
        private set

    fun connect(resolver: ResolveVideo, launcher: StartQueue) {
        resolve = resolver
        start = launcher
    }
}

package com.github.tvbox.osc.mobile.ext.videodownload

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 由管理器在主线程调用。取消中的任务继续占用名额，直到旧传输完全退出。 */
internal class DownloadQueue(
    private val scope: CoroutineScope,
    private val tasks: () -> List<DownloadTask>,
    private val limit: () -> Int = { DEFAULT_DOWNLOADS },
    private val download: suspend (DownloadTask) -> Unit,
) {
    private val jobs = mutableMapOf<String, Job>()
    private val transfers = mutableMapOf<String, DownloadTransfer>()
    private var starting = false

    fun job(id: String): Job? = jobs[id]

    fun track(id: String, transfer: DownloadTransfer?) {
        if (transfer == null) transfers.remove(id) else transfers[id] = transfer
    }

    fun isCurrent(id: String, transfer: DownloadTransfer) = transfers[id] === transfer

    fun cancel(id: String) {
        transfers.remove(id)?.cancel()
        jobs[id]?.cancel()
    }

    fun start() {
        if (starting) return
        starting = true
        try {
            while (jobs.size < limit().coerceIn(1, MAX_DOWNLOADS)) {
                val task = tasks().firstOrNull { it.status == DownloadStatus.QUEUED && it.id !in jobs } ?: break
                val job = scope.launch(start = CoroutineStart.LAZY) { download(task) }
                jobs[task.id] = job
                job.invokeOnCompletion {
                    scope.launch {
                        transfers.remove(task.id)
                        jobs.remove(task.id)
                        start()
                    }
                }
                job.start()
            }
        } finally {
            starting = false
        }
    }

}

internal const val DEFAULT_DOWNLOADS = 4
internal const val MAX_DOWNLOADS = 6

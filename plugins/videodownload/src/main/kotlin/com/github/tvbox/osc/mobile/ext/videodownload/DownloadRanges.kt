package com.github.tvbox.osc.mobile.ext.videodownload

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class RangePlan(val total: Long, val etag: String, val signature: String, val extension: String)

/** 三段写入同一个文件。稀疏文件的长度不代表已下载字节数，分别记录每一段的实际进度。 */
internal class DownloadRanges(private val plan: RangePlan, private val media: File, private val metadata: File) {
    val file = File(media, RANGE_PART)
    private val index = File(metadata, RANGE_INDEX)
    private val sizes = LongArray(COUNT)
    private var sinceSave = 0L
    private var downloaded = 0L

    fun start(i: Int): Long = if (i == COUNT) plan.total else plan.total / COUNT * i
    fun position(i: Int) = start(i) + sizes[i]

    init {
        val lines = if (index.isFile && file.isFile) index.readLines() else emptyList()
        val length = file.length()
        val valid = lines.size == COUNT + 1 && lines[0] == plan.signature && length <= plan.total &&
            (0 until COUNT).all { i ->
                val size = lines[i + 1].toLongOrNull() ?: return@all false
                sizes[i] = size
                size in 0..(start(i + 1) - start(i)) && (size == 0L || start(i) + size <= length)
            }
        if (!valid) {
            sizes.fill(0L)
            RandomAccessFile(file, "rw").use { it.setLength(0) }
            checkpoint()
        }
        for (size in sizes) downloaded += size
        val free = media.usableSpace
        if (free > 0 && plan.total - downloaded > free) throw DownloadError("存储空间不足")
    }

    @Synchronized
    fun advance(i: Int, bytes: Int, report: (Long) -> Unit) {
        sizes[i] += bytes.toLong()
        downloaded += bytes.toLong()
        sinceSave += bytes.toLong()
        if (sinceSave >= 4L * 1024 * 1024) checkpoint()
        report(downloaded)
    }

    fun checkpoint() {
        val temp = File(metadata, "ranges.tmp")
        val record = buildString {
            appendLine(plan.signature)
            for (size in sizes) appendLine(size)
        }
        temp.writeText(record)
        Files.move(temp.toPath(), index.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        sinceSave = 0L
    }

    fun complete() = downloaded == plan.total && file.length() == plan.total

    companion object {
        const val COUNT = 3
        const val RANGE_PART = "video.ranges.part"
        const val RANGE_INDEX = "ranges"

        fun clear(media: File, metadata: File) {
            File(media, RANGE_PART).delete()
            File(metadata, RANGE_INDEX).delete()
            File(metadata, "ranges.tmp").delete()
        }
    }
}

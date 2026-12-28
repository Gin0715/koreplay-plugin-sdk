package com.github.tvbox.osc.mobile.ext.videodownload

import okhttp3.HttpUrl
import java.io.File
import java.io.IOException
import java.net.URI

internal class DownloadError(message: String, val retryable: Boolean = false, val retryAfterMs: Long = 0L) : IOException(message)

internal data class HlsPart(val url: HttpUrl, val file: String, val encrypted: Boolean = false)
internal data class HlsKey(val url: HttpUrl, val file: String)

// 只对目录编码一次。分片名均由插件生成，只包含 ASCII 字母、数字和点。
internal fun publicPartBase(directory: File): String =
    URI("file", "", directory.toURI().path.trimEnd('/') + "/", null).toASCIIString()

internal data class OfflineHls(val playlist: String, val parts: List<HlsPart>, val keys: List<HlsKey>) {
    /** 私有播放清单仅将生成的分片名指向公共目录，密钥仍用同目录相对路径。 */
    fun playlistForPublicParts(directory: File): String {
        val base = publicPartBase(directory)
        return playlist.split('\n').joinToString("\n") { line ->
            when {
                isHlsPart(line) -> base + line
                line.startsWith("#EXT-X-MAP:URI=") -> {
                    val name = line.substringAfter('"').substringBefore('"')
                    require(isHlsPart(name))
                    "#EXT-X-MAP:URI=\"$base$name\""
                }
                else -> line
            }
        }
    }

    companion object {
        private val bandwidth = Regex("(?:^|[:,])BANDWIDTH=(\\d+)")
        private val mapUri = Regex("^#EXT-X-MAP:URI=\"([^\"]+)\"$")

        fun lines(text: String): List<String> {
            val clean = if (text.startsWith("\uFEFF")) text.substring(1) else text
            val lines = clean.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.firstOrNull() != "#EXTM3U") throw DownloadError("没有取得有效的 HLS 播放列表")
            if (lines.any { it.startsWith("#EXT-X-SESSION-KEY:") }) {
                throw DownloadError("暂不支持带会话密钥的 HLS")
            }
            return lines
        }

        private val keyAttribute = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,"]+)(?:,|$)""")
        private val ivPattern = Regex("0[xX][0-9a-fA-F]{1,32}")

        // Parse quoted values as a whole. A URI may itself contain commas and equals signs.
        private fun keyAttributes(line: String): Map<String, String> {
            val raw = line.substringAfter(':')
            val attrs = mutableMapOf<String, String>()
            var start = 0
            for (match in keyAttribute.findAll(raw)) {
                val name = match.groupValues[1]
                if (match.range.first != start || name in attrs) throw DownloadError("HLS 密钥信息无效")
                val value = match.groupValues[2]
                attrs[name] = if (value.startsWith('"')) value.substring(1, value.lastIndex) else value
                start = match.range.last + 1
            }
            if (start != raw.length || raw.endsWith(',')) throw DownloadError("HLS 密钥信息无效")
            if (attrs["METHOD"] == "NONE" && attrs.size == 1) return attrs
            if (attrs["METHOD"] != "AES-128" || (attrs["KEYFORMAT"] ?: "identity") != "identity" ||
                (attrs["KEYFORMATVERSIONS"] ?: "1") != "1") {
                throw DownloadError("仅支持标准 AES-128 HLS，不支持 SAMPLE-AES 或 DRM")
            }
            if (attrs["URI"].isNullOrBlank() || attrs["IV"]?.matches(ivPattern) == false) {
                throw DownloadError("HLS 密钥信息无效")
            }
            return attrs
        }

        /** 主列表优先选择音视频合一的最高带宽版本。 */
        fun variant(base: HttpUrl, lines: List<String>): HttpUrl? {
            val variants = lines.indices.filter { lines[it].startsWith("#EXT-X-STREAM-INF:") }
            if (variants.isEmpty()) return null
            val index = variants.filter { !lines[it].contains("AUDIO=") }
                .maxByOrNull { bandwidth.find(lines[it])?.groupValues?.get(1)?.toLongOrNull() ?: 0L }
                ?: throw DownloadError("暂不支持分离音轨的 HLS")
            return resolve(base, lines.getOrNull(index + 1).orEmpty())
        }

        /** 将媒体播放列表改写为只引用本地文件的清单。 */
        fun media(base: HttpUrl, lines: List<String>): OfflineHls {
            if ("#EXT-X-ENDLIST" !in lines) throw DownloadError("不支持直播或尚未结束的 HLS")
            val parts = mutableListOf<HlsPart>()
            val keys = linkedMapOf<HttpUrl, HlsKey>()
            var encrypted = false
            var explicitIv = false
            var fragmented = false
            var pending = false
            var segments = 0
            val local = buildString {
                appendLine("#EXTM3U")
                for (line in lines.drop(1)) {
                    val tag = line.substringBefore(':')
                    when (tag) {
                        "#EXT-X-KEY" -> {
                            val attrs = keyAttributes(line)
                            encrypted = attrs["METHOD"] == "AES-128"
                            explicitIv = "IV" in attrs
                            if (!encrypted) {
                                appendLine("#EXT-X-KEY:METHOD=NONE")
                            } else {
                                val url = resolve(base, attrs.getValue("URI"))
                                val key = keys.getOrPut(url) { HlsKey(url, "key${keys.size}.bin") }
                                append("#EXT-X-KEY:METHOD=AES-128,URI=\"${key.file}\"")
                                attrs["IV"]?.let { append(",IV=$it") }
                                appendLine()
                            }
                        }
                        "#EXT-X-VERSION", "#EXT-X-TARGETDURATION", "#EXT-X-MEDIA-SEQUENCE",
                        "#EXT-X-DISCONTINUITY", "#EXT-X-DISCONTINUITY-SEQUENCE",
                        "#EXT-X-INDEPENDENT-SEGMENTS", "#EXT-X-PLAYLIST-TYPE" -> appendLine(line)
                        "#EXT-X-BYTERANGE", "#EXT-X-GAP", "#EXT-X-I-FRAMES-ONLY",
                        "#EXT-X-DEFINE", "#EXT-X-PART", "#EXT-X-SKIP" ->
                            throw DownloadError("暂不支持此 HLS 分片格式（$tag）")
                        "#EXT-X-MAP" -> {
                            if (encrypted && !explicitIv) throw DownloadError("加密的 HLS 初始化分片缺少 IV")
                            val uri = mapUri.matchEntire(line)?.groupValues?.get(1)
                                ?: throw DownloadError("暂不支持此 HLS 初始化分片")
                            val file = "init${parts.size}.mp4"
                            parts += HlsPart(resolve(base, uri), file, encrypted)
                            appendLine("#EXT-X-MAP:URI=\"$file\"")
                            fragmented = true
                        }
                        "#EXTINF" -> {
                            val duration = line.substringAfter(':').substringBefore(',')
                            if (pending || duration.toDoubleOrNull()?.let { it.isFinite() && it >= 0 } != true) {
                                throw DownloadError("HLS 分片时长无效")
                            }
                            appendLine("#EXTINF:$duration,")
                            pending = true
                        }
                        else -> if (!line.startsWith('#')) {
                            if (!pending) throw DownloadError("HLS 分片信息不完整")
                            val file = "seg${segments++}." + if (fragmented) "m4s" else "ts"
                            parts += HlsPart(resolve(base, line), file, encrypted)
                            appendLine(file)
                            pending = false
                        }
                    }
                }
                appendLine("#EXT-X-ENDLIST")
            }
            if (pending || segments == 0) throw DownloadError("HLS 播放列表缺少分片")
            return OfflineHls(local, parts, keys.values.toList())
        }

        private fun resolve(base: HttpUrl, path: String): HttpUrl {
            if (path.isBlank() || path.startsWith('#')) throw DownloadError("HLS 分片地址为空")
            return base.resolve(path) ?: throw DownloadError("不支持该 HLS 地址")
        }
    }
}

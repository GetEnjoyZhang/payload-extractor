package com.zcode.payloadextractor.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * 可按字节区间读取的数据源。
 * 在线提取用 [HttpRangeSource]（HTTP Range），本地解包用 [FileRangeSource]（本地文件），
 * zip / payload 的解析只依赖这个接口，两种来源共用同一套代码。
 */
interface RangeSource : Closeable {
    /** 数据总长度 */
    val size: Long

    /** 读取闭区间 [start, endIncl]，返回恰好 endIncl - start + 1 字节。 */
    fun readRange(start: Long, endIncl: Long, checkCancel: () -> Unit = {}): ByteArray

    /** 顺序读取闭区间 [start, endIncl] 的流。 */
    fun openStream(start: Long, endIncl: Long): InputStream
}

/** 通过 HTTP Range 请求读取远程文件。 */
class HttpRangeSource(private val url: String) : RangeSource {

    @Volatile override var size: Long = -1L
        private set

    // 自适应限速：部分 CDN（如魅族使用的七牛）按 IP 限制约 1 次/秒，
    // 触发 429 后自动放慢后续请求并重试，避免直接失败。
    @Volatile private var nextAllowedAt = 0L

    // 部分固件 CDN（如魅族 firmware-res.flyme.com）开启了防盗链，空 Referer 直接 403；
    // 被拒后补上目标站点自己的源地址重试，之后的请求都带上。
    @Volatile private var useReferer = false

    private fun conn(): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000
        c.readTimeout = 120000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", USER_AGENT)
        if (useReferer) c.setRequestProperty("Referer", sameOriginReferer(url))
        return c
    }

    private fun sleepQuietly(ms: Long) {
        if (ms <= 0) return
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    /** 发起一次 Range 请求并要求返回 206；限流自动重试，403 时补 Referer 再试一次。 */
    private fun open206(start: Long, endIncl: Long): HttpURLConnection {
        var attempt = 0
        while (true) {
            sleepQuietly(nextAllowedAt - System.currentTimeMillis())
            val c = conn()
            c.setRequestProperty("Range", "bytes=$start-$endIncl")
            val code = try {
                c.connect()
                c.responseCode
            } catch (e: IOException) {
                c.disconnect()
                if (attempt < MAX_RETRY) {
                    attempt++
                    sleepQuietly(RATE_GAP_MS * attempt)
                    continue
                }
                throw e
            }
            if (code == 206) {
                if (size < 0) {
                    c.getHeaderField("Content-Range")?.let {
                        size = it.substringAfterLast('/').toLongOrNull() ?: -1L
                    }
                }
                return c
            }
            c.disconnect()
            if ((code == 429 || code == 503) && attempt < MAX_RETRY) {
                attempt++
                nextAllowedAt = System.currentTimeMillis() + RATE_GAP_MS
                sleepQuietly(RATE_GAP_MS * attempt)
                continue
            }
            if (code == 403 && !useReferer) {
                useReferer = true
                continue
            }
            throw IOException(describe(code))
        }
    }

    override fun readRange(start: Long, endIncl: Long, checkCancel: () -> Unit): ByteArray {
        open206(start, endIncl).inputStream.use { ins ->
            val expect = endIncl - start + 1
            val out = ByteArrayOutputStream(expect.toInt().coerceAtLeast(64))
            val buf = ByteArray(BUF)
            while (true) {
                checkCancel()
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            if (out.size().toLong() != expect)
                throw IOException("分段下载数据不完整: 期望 $expect 实际 ${out.size()}")
            return out.toByteArray()
        }
    }

    override fun openStream(start: Long, endIncl: Long): InputStream =
        open206(start, endIncl).inputStream

    override fun close() {}

    private fun describe(code: Int): String = when (code) {
        403 -> "服务器拒绝访问(HTTP 403)：链接可能已过期，请重新获取下载链接后再试"
        404 -> "文件不存在(HTTP 404)：链接可能已失效，请重新获取"
        401 -> "链接需要登录或鉴权(HTTP 401)，请使用可直接下载的直链"
        in 300..399 -> "链接发生跳转但无法自动跟随(HTTP $code)，请粘贴最终的 zip 直链"
        else -> "服务器不支持 Range 分段下载 (HTTP $code)"
    }

    companion object {
        private const val BUF = 1 shl 16
        private const val MAX_RETRY = 4
        private const val RATE_GAP_MS = 1200L
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) PayloadExtractor/1.5"

        /** 目标站点自己协议+域名+端口组成的 Referer：防盗链只校验“非空”，不会泄露来源页面。 */
        fun sameOriginReferer(url: String): String = try {
            val u = URL(url)
            "${u.protocol}://${u.host}${if (u.port > 0) ":${u.port}" else ""}/"
        } catch (_: Exception) {
            "https://example.com/"
        }
    }
}

/** 读取本地文件（FileChannel）。传入的 channel 由本对象负责关闭。 */
class FileRangeSource(
    private val ch: FileChannel,
    override val size: Long,
    private val onClose: () -> Unit = {}
) : RangeSource {

    init {
        require(size >= 0) { "文件大小无效: $size" }
    }

    override fun readRange(start: Long, endIncl: Long, checkCancel: () -> Unit): ByteArray {
        val expect = endIncl - start + 1
        if (expect > Int.MAX_VALUE.toLong()) throw IOException("读取区间过大: $expect")
        val out = ByteArray(expect.toInt())
        var pos = start
        var got = 0
        while (got < out.size) {
            checkCancel()
            val n = ch.read(ByteBuffer.wrap(out, got, out.size - got), pos)
            if (n < 0) throw IOException("文件数据不完整: 期望 $expect 实际 $got")
            pos += n
            got += n
        }
        return out
    }

    override fun openStream(start: Long, endIncl: Long): InputStream = ChannelStream(ch, start, endIncl)

    override fun close() {
        try { ch.close() } finally { runCatching { onClose() } }
    }

    private class ChannelStream(
        private val ch: FileChannel, private var pos: Long, private val end: Long
    ) : InputStream() {
        private val one = ByteArray(1)

        override fun read(): Int {
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos > end || len == 0) return if (len == 0) 0 else -1
            val want = minOf(len.toLong(), end - pos + 1).toInt()
            val n = ch.read(ByteBuffer.wrap(b, off, want), pos)
            if (n <= 0) return -1
            pos += n
            return n
        }

        // 顺序流由 RemoteZip 的 use{} 关闭；channel 的生命周期归 FileRangeSource 管
        override fun close() {}
    }
}

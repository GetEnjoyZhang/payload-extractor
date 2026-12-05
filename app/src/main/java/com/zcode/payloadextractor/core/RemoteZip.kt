package com.zcode.payloadextractor.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * 解析一个可按字节区间读取的 ZIP（或脱离 OTA 包的裸 payload.bin）：
 * - open(): 读取文件尾部解析 EOCD/ZIP64 中央目录，列出全部条目
 * - readRange()/readEntryBytes(): 按字节区间读取
 * - streamEntry(): 流式读取条目内容（deflate 自动解压），支持进度回调
 *
 * 数据来源是 [RangeSource]：在线是 HTTP Range，本地是文件，解析逻辑对两者一视同仁。
 */
class RemoteZip(val url: String, private val src: RangeSource) : Closeable {

    constructor(url: String) : this(url, HttpRangeSource(url))

    class Entry(
        val name: String, val method: Int, val csize: Long,
        val usize: Long, val lho: Long, val crc: Long = 0
    ) {
        val randomAccess: Boolean get() = method == 0
        override fun toString() = name
    }

    val totalSize: Long get() = src.size

    private val entries = ArrayList<Entry>()

    // 条目名 -> 数据区偏移。每取一次都要多读一个本地文件头（在线就是一次请求），
    // 限流的 CDN（魅族等）下能省下不少请求。
    private val dataOffsets = HashMap<String, Long>()

    // 整个数据源就是一个 payload.bin（不在 zip 里）
    private var barePayload = false

    fun listEntries(): List<Entry> = entries

    override fun close() {
        runCatching { src.close() }
    }

    fun readRange(start: Long, endIncl: Long, checkCancel: () -> Unit = {}): ByteArray =
        src.readRange(start, endIncl, checkCancel)

    private fun streamRange(start: Long, endIncl: Long): InputStream =
        src.openStream(start, endIncl)

    private class NotAZipException(msg: String) : IOException(msg)

    fun open() {
        try {
            openZip()
        } catch (e: NotAZipException) {
            // 不是 zip：看看是不是脱离 OTA 包的裸 payload.bin
            val head = try {
                if (totalSize < 24) throw e
                readRange(0, 23)
            } catch (_: Exception) {
                throw e
            }
            val isPayload = head[0] == 'C'.code.toByte() && head[1] == 'r'.code.toByte() &&
                head[2] == 'A'.code.toByte() && head[3] == 'U'.code.toByte()
            if (!isPayload) throw e
            initBare("payload.bin")
        }
    }

    private fun openZip() {
        // 1. 探测: 服务器是否支持 Range（HttpRangeSource 内含 429 限流重试与 403 补 Referer）
        val probe = streamRange(0, 0)
        try { probe.close() } catch (_: Exception) {}
        if (totalSize < 0) throw IOException("响应缺少 Content-Range 头")
        if (totalSize < 64) throw IOException("文件太小，不是有效的 zip")

        // 2. 尾部找 EOCD (含 ZIP64)
        val tailLen = minOf(70000L, totalSize)
        val tail = readRange(totalSize - tailLen, totalSize - 1)

        var eocdPos = -1
        var i = tail.size - 22
        while (i >= 0) {
            if (sigAt(tail, i, SIG_EOCD)) { eocdPos = i; break }
            i--
        }
        if (eocdPos < 0) throw NotAZipException("未找到 ZIP 目录(EOCD)，可能不是 zip 文件")

        val eb = ByteBuffer.wrap(tail, eocdPos + 4, 18).order(ByteOrder.LITTLE_ENDIAN)
        eb.short; eb.short; eb.short
        val cdEntries = eb.short.toInt() and 0xffff
        var cdSize = eb.int.toLong() and 0xffffffffL
        var cdOff = eb.int.toLong() and 0xffffffffL

        if (cdOff == 0xffffffffL || cdSize == 0xffffffffL || cdEntries == 0xffff) {
            // ZIP64: 定位器 -> ZIP64 EOCD
            var locPos = -1
            var j = tail.size - 20
            while (j >= 0) {
                if (sigAt(tail, j, SIG_ZIP64_LOC)) { locPos = j; break }
                j--
            }
            if (locPos < 0) throw NotAZipException("ZIP64 定位器未找到")
            val z64Off = ByteBuffer.wrap(tail, locPos + 8, 8)
                .order(ByteOrder.LITTLE_ENDIAN).long
            val z = readRange(z64Off, z64Off + 55)
            if (!sigAt(z, 0, SIG_ZIP64_EOCD)) throw IOException("ZIP64 EOCD 校验失败")
            cdSize = ByteBuffer.wrap(z, 40, 8).order(ByteOrder.LITTLE_ENDIAN).long
            cdOff = ByteBuffer.wrap(z, 48, 8).order(ByteOrder.LITTLE_ENDIAN).long
        }

        // 3. 读取中央目录并解析条目
        val cd = readRange(cdOff, cdOff + cdSize - 1)
        var p = 0
        while (p + 46 <= cd.size && sigAt(cd, p, SIG_CDH)) {
            val b = ByteBuffer.wrap(cd, p + 4, 42).order(ByteOrder.LITTLE_ENDIAN)
            b.short // version made
            b.short // version needed
            b.short // flags
            val method = b.short.toInt() and 0xffff
            b.short; b.short // time, date
            val crc = b.int.toLong() and 0xffffffffL
            var csize = b.int.toLong() and 0xffffffffL
            var usize = b.int.toLong() and 0xffffffffL
            val nlen = b.short.toInt() and 0xffff
            val elen = b.short.toInt() and 0xffff
            val clen = b.short.toInt() and 0xffff
            b.short // disk
            b.short // internal attr
            b.int   // external attr
            var lho = b.int.toLong() and 0xffffffffL

            val name = String(cd, p + 46, nlen, Charsets.UTF_8)
            val extra = cd.copyOfRange(p + 46 + nlen, p + 46 + nlen + elen)

            // ZIP64 扩展字段
            if (usize == 0xffffffffL || csize == 0xffffffffL || lho == 0xffffffffL) {
                var q = 0
                while (q + 4 <= extra.size) {
                    val id = ByteBuffer.wrap(extra, q, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
                    val sz = ByteBuffer.wrap(extra, q + 2, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
                    if (id == 0x0001) {
                        var r = q + 4
                        if (usize == 0xffffffffL && r + 8 <= q + 4 + sz) {
                            usize = ByteBuffer.wrap(extra, r, 8).order(ByteOrder.LITTLE_ENDIAN).long; r += 8
                        }
                        if (csize == 0xffffffffL && r + 8 <= q + 4 + sz) {
                            csize = ByteBuffer.wrap(extra, r, 8).order(ByteOrder.LITTLE_ENDIAN).long; r += 8
                        }
                        if (lho == 0xffffffffL && r + 8 <= q + 4 + sz) {
                            lho = ByteBuffer.wrap(extra, r, 8).order(ByteOrder.LITTLE_ENDIAN).long; r += 8
                        }
                        break
                    }
                    q += 4 + sz
                }
            }
            entries.add(Entry(name, method, csize, usize, lho, crc))
            p += 46 + nlen + elen + clen
        }
        if (entries.isEmpty()) throw IOException("ZIP 目录中没有条目")
    }

    private fun initBare(name: String) {
        entries.clear()
        entries.add(Entry(name, 0, totalSize, totalSize, 0))
        dataOffsets[name] = 0L
        barePayload = true
    }

    /** 条目数据区在 zip 中的绝对偏移（需要再读一次本地文件头）。 */
    fun dataOffset(e: Entry): Long {
        if (barePayload) return 0
        return dataOffsets.getOrPut(e.name) {
            val lh = readRange(e.lho, e.lho + 29)
            if (!sigAt(lh, 0, SIG_LFH)) throw IOException("本地文件头校验失败: ${e.name}")
            val nb = ByteBuffer.wrap(lh, 26, 4).order(ByteOrder.LITTLE_ENDIAN)
            val nlen = nb.short.toInt() and 0xffff
            val elen = nb.short.toInt() and 0xffff
            e.lho + 30 + nlen + elen
        }
    }

    /** 读取条目内部 [off, off+len) 的一段数据（解压后的）。payload.bin manifest 用。 */
    fun readEntryBytes(e: Entry, off: Long, len: Int, checkCancel: () -> Unit = {}): ByteArray {
        val dOff = dataOffset(e)
        return when (e.method) {
            0 -> readRange(dOff + off, dOff + off + len - 1, checkCancel)
            8 -> {
                var skipped = 0L
                val out = ByteArrayOutputStream(len)
                streamRange(dOff, dOff + e.csize - 1).use { raw ->
                    InflaterInputStream(raw, Inflater(true), BUF).use { ins ->
                        val buf = ByteArray(BUF)
                        while (out.size() < len) {
                            checkCancel()
                            val want = if (skipped < off)
                                ((off - skipped).coerceAtMost(BUF.toLong())).toInt()
                            else (len - out.size()).coerceAtMost(BUF)
                            val n = ins.read(buf, 0, want)
                            if (n < 0) throw IOException("条目数据提前结束: ${e.name}")
                            if (skipped < off) skipped += n else out.write(buf, 0, n)
                        }
                    }
                }
                out.toByteArray()
            }
            else -> throw IOException("不支持的 zip 压缩方式 method=$e.method (${e.name})")
        }
    }

    /** 流式读取整个条目，onCompressed 汇报压缩侧进度，body 收到解压后的流。 */
    fun <T> streamEntry(
        e: Entry,
        onCompressed: (Long, Long) -> Unit,
        body: (InputStream) -> T,
        checkCancel: () -> Unit = {}
    ): T {
        val dOff = dataOffset(e)
        streamRange(dOff, dOff + e.csize - 1).use { raw ->
            val counting = CountingStream(raw, onCompressed, checkCancel)
            val src: InputStream = if (e.method == 8)
                InflaterInputStream(counting, Inflater(true), BUF) else counting
            return body(src)
        }
    }

    /** 提取整个条目到输出流。 */
    fun extractEntry(e: Entry, out: OutputStream, onProgress: (Long, Long) -> Unit, checkCancel: () -> Unit = {}) {
        streamEntry(e, { c, _ -> onProgress(c, e.csize) }, { ins ->
            val buf = ByteArray(BUF)
            while (true) {
                checkCancel()
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }, checkCancel)
    }

    private class CountingStream(
        ins: InputStream,
        private val onCount: (Long, Long) -> Unit,
        private val checkCancel: () -> Unit
    ) : InputStream() {
        private val src: InputStream = ins
        var count = 0L
            private set
        private val one = ByteArray(1)
        private var lastCheck = 0L

        override fun read(): Int {
            val n = src.read(one, 0, 1)
            if (n > 0) { count += n; onCount(count, -1); maybeCancel() }
            return if (n == 1) one[0].toInt() and 0xff else -1
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = src.read(b, off, len)
            if (n > 0) { count += n; onCount(count, -1); maybeCancel() }
            return n
        }
        private fun maybeCancel() {
            if (count - lastCheck > (1 shl 19)) { lastCheck = count; checkCancel() }
        }
        override fun close() = src.close()
    }

    companion object {
        private const val BUF = 1 shl 16
        private const val SIG_EOCD = 0x06054b50
        private const val SIG_CDH = 0x02014b50
        private const val SIG_LFH = 0x04034b50
        private const val SIG_ZIP64_LOC = 0x07064b50
        private const val SIG_ZIP64_EOCD = 0x06064b50

        /** 用任意可随机访问的数据源解析（本地解包用）。 */
        fun of(name: String, src: RangeSource): RemoteZip = RemoteZip(name, src)

        /** 整个数据源就是一个 payload.bin（不在 zip 里），不需要再调用 open()。 */
        fun ofPayload(name: String, src: RangeSource): RemoteZip =
            RemoteZip(name, src).also { it.initBare(name) }

        private fun sigAt(b: ByteArray, p: Int, sig: Int): Boolean =
            p + 4 <= b.size &&
                b[p].toInt() == (sig and 0xff) &&
                b[p + 1].toInt() == ((sig shr 8) and 0xff) &&
                b[p + 2].toInt() == ((sig shr 16) and 0xff) &&
                b[p + 3].toInt() == ((sig shr 24) and 0xff)
    }
}

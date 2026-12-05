package test

import com.zcode.payloadextractor.core.DynamicUrl
import com.zcode.payloadextractor.core.Extractor
import com.zcode.payloadextractor.core.OutputImage
import com.zcode.payloadextractor.core.PayloadReader
import com.zcode.payloadextractor.core.RemoteZip
import java.io.File
import java.security.MessageDigest

/**
 * 魅族真实 OTA 链路的端到端诊断。
 *
 * 魅族固件 CDN 开了防盗链（空 Referer 一律 403），官网固件页给的是 302 跳转的下载入口链接。
 * 这里从入口链接开始走完整流程：换址 -> 解析 zip -> 解析 payload -> 提取分区并比对 SHA-256。
 *
 * 用法: java -cp ... test.MeizuDiagKt <链接> [分区名，默认 init_boot]
 *   链接可以是 https://www.flyme.com/zh/download?key=... 或最终的 zip 直链
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        p("用法: MeizuDiagKt <OTA 链接> [分区名]")
        return
    }
    val want = args.getOrElse(1) { "init_boot" }
    val t0 = System.currentTimeMillis()
    var url = args[0]
    p("输入链接: ${url.take(90)}${if (url.length > 90) "…" else ""}")
    if (DynamicUrl.isDynamic(url)) {
        url = DynamicUrl.resolve(url)
        p("换址后  : ${url.take(90)}${if (url.length > 90) "…" else ""}")
    }

    val z = RemoteZip(url)
    z.open()
    p("zip 大小: %.2f GiB, 条目数: ${z.listEntries().size}".format(z.totalSize / 1073741824.0))
    z.listEntries().forEach { p("  ${if (it.method == 0) "STORED" else "DEFLATE"} u=${it.usize}  ${it.name}") }

    val e = z.listEntries().first { it.name.endsWith("payload.bin") }
    val mf = PayloadReader.parse { off, len -> z.readEntryBytes(e, off, len) }
    p("manifest : block=${mf.blockSize}, 分区 ${mf.partitions.size} 个, dataStart=${mf.dataStart}")
    val part = mf.partitions.firstOrNull { it.name == want }
        ?: throw IllegalStateException("没有分区 $want")
    p("分区     : ${part.name} size=${part.size} ops=${part.ops.size} hash=${if (part.imageHash != null) "有" else "无"}")

    val out = File.createTempFile("meizu_${part.name}_", ".img").also { it.deleteOnExit() }
    val sink = OutputImage.of(out)
    Extractor.extractPartition(z, e, mf, part, sink, { _, cur, total -> print("\r    下载 $cur/$total") })
    sink.close()
    println()

    val sha = MessageDigest.getInstance("SHA-256").digest(out.readBytes()).joinToString("") { "%02x".format(it) }
    val expect = part.imageHash?.joinToString("") { "%02x".format(it) }
    p("sha256   : $sha")
    p("manifest : $expect")
    val head = out.readBytes().sliceArray(0 until 8).decodeToString()
    p("魔数     : ${head.replace("\u0000", "·")}")
    p(if (sha == expect) "✓ 校验通过 (${(System.currentTimeMillis() - t0) / 1000.0} 秒)" else "✗ 校验失败")
    out.delete()
    check(sha == expect) { "SHA-256 与 manifest 不符" }
}

private fun p(s: String) { println(s); System.out.flush() }

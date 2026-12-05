package com.zcode.payloadextractor

import android.content.Context
import android.net.Uri
import android.os.Build
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 应用内「反馈」的素材收集：把版本 / 机型 / 数据来源 / 最近错误 / 上次崩溃拼成一份报告，
 * 由用户看过之后自己带到 GitHub 新建 Issue 或复制走。本模块不上传任何内容。
 */
object Feedback {
    const val REPO_URL = "https://github.com/GetEnjoyZhang/payload-extractor"

    private const val MAX_ERRORS = 8
    private const val KEY_CRASH = "crash"
    private const val URL_LIMIT = 7000 // 浏览器地址栏能接受的长度，超出时裁剪崩溃堆栈
    private val errors = ArrayDeque<String>()

    /** 当前数据来源（“在线链接 域名”或“本地文件 文件名”），解析成功后由界面设置。 */
    @Volatile var source: String = ""

    fun record(msg: String) {
        synchronized(errors) {
            if (errors.size >= MAX_ERRORS) errors.removeFirst()
            errors.addLast("${time()} $msg")
        }
    }

    fun recordError(stage: String, e: Throwable?) {
        val what = e?.message?.takeIf { it.isNotBlank() } ?: e?.javaClass?.simpleName ?: "未知错误"
        record("$stage：$what")
    }

    fun recentErrors(): List<String> = synchronized(errors) { errors.toList() }

    /** 崩溃堆栈落盘（同步写），重启后还能带进反馈里。 */
    fun saveCrash(ctx: Context, e: Throwable) {
        runCatching {
            ctx.getSharedPreferences("feedback", Context.MODE_PRIVATE)
                .edit().putString(KEY_CRASH, "${time()}\n${e.stackTraceToString().take(8000)}")
                .commit()
        }
    }

    fun crashReport(ctx: Context): String? = runCatching {
        ctx.getSharedPreferences("feedback", Context.MODE_PRIVATE).getString(KEY_CRASH, null)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun clearCrash(ctx: Context) {
        runCatching {
            ctx.getSharedPreferences("feedback", Context.MODE_PRIVATE).edit().remove(KEY_CRASH).apply()
        }
    }

    /**
     * GitHub 新建 Issue 的地址，标题和正文已填好；用户在浏览器里确认后提交。
     * 中文经 URL 编码后一个字最长占 9 个字符，所以按“完整 → 少量堆栈 → 精简”逐级压缩，
     * 仍超长才做硬截断（完整内容用「复制」拿）。
     */
    fun issueUrl(ctx: Context, description: String, includeUrl: Boolean, url: String): Uri {
        val title = description.trim().lineSequence().firstOrNull { it.isNotBlank() }
            ?.trim()?.take(60) ?: "App 问题反馈"
        fun build(body: String): String =
            Uri.parse("$REPO_URL/issues/new").buildUpon()
                .appendQueryParameter("title", title)
                .appendQueryParameter("body", body)
                .build().toString()

        var out = build(report(ctx, description, includeUrl, url, crashLimit = 3000))
        if (out.length > URL_LIMIT) out = build(report(ctx, description, includeUrl, url, crashLimit = 600))
        if (out.length > URL_LIMIT) {
            val head = "> 反馈内容过长，此处有精简；完整报告请回到 App 用「复制内容」获取。\n\n"
            val errs = recentErrors().takeLast(4).joinToString("\n") { "- " + it.take(120) }
            val compact = buildString {
                append(head)
                append("### 问题描述\n").append(description.trim().take(500))
                append("\n\n### 环境\n")
                append("- 应用版本：").append(versionName(ctx)).append(" (").append(versionCode(ctx)).append(")\n")
                append("- 系统：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
                append("- 机型：${Build.MODEL} (${Build.DEVICE})\n")
                if (source.isNotEmpty()) append("- 数据来源：").append(source).append('\n')
                if (includeUrl && url.isNotBlank()) append("\n### OTA 链接\n").append(url.trim().take(600)).append('\n')
                if (errs.isNotEmpty()) append("\n### 最近错误\n").append(errs).append('\n')
            }
            out = build(compact)
        }
        if (out.length > URL_LIMIT) {
            var cut = out.substring(0, URL_LIMIT)
            // 别把一个百分号编码从中间切断
            val pct = cut.lastIndexOf('%')
            if (pct > cut.length - 3) cut = cut.substring(0, pct)
            out = cut
        }
        return Uri.parse(out)
    }

    fun report(ctx: Context, description: String, includeUrl: Boolean, url: String, crashLimit: Int = 8000): String {
        val sb = StringBuilder()
        sb.append("### 问题描述\n")
            .append(description.trim().ifEmpty { "（请补充：做了什么、预期什么、实际发生了什么）" })
        sb.append("\n\n### 环境\n")
        sb.append("- 应用版本：").append(versionName(ctx)).append(" (").append(versionCode(ctx)).append(")\n")
        sb.append("- 系统：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        sb.append("- 机型：${Build.MODEL} (${Build.DEVICE})\n")
        if (source.isNotEmpty()) sb.append("- 数据来源：").append(source).append('\n')
        if (includeUrl && url.isNotBlank()) sb.append("\n### OTA 链接\n").append(url.trim()).append('\n')
        val errs = recentErrors()
        if (errs.isNotEmpty()) {
            sb.append("\n### 最近错误\n")
            for (e in errs) sb.append("- ").append(e.take(300)).append('\n')
        }
        crashReport(ctx)?.let { sb.append("\n### 上次崩溃\n```\n").append(it.take(crashLimit)).append("\n```\n") }
        return sb.toString()
    }

    private fun versionName(ctx: Context): String = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }

    @Suppress("DEPRECATION")
    private fun versionCode(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode.toString()
    } catch (_: Exception) { "?" }

    private fun time() = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
}

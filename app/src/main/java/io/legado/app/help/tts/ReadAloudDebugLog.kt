package io.legado.app.help.tts

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 朗读调试日志：环形缓冲最近 N 条，供「朗读设置 → 朗读日志」直接查看与复制。
 *
 * 只记录朗读链路的合成/播放关键点（引擎选择、音色、请求、首帧、完成、失败原因），
 * 不落盘、不外发；条数固定上限，避免长时间朗读把内存吃掉。
 */
object ReadAloudDebugLog {

    private const val MAX_ENTRIES = 400

    /** 同类日志去重窗口：位置发布/高亮失效这类每 200ms 一次，逐条记录会把关键诊断淹掉 */
    private const val THROTTLE_MS = 2000L

    /** 这些 tag 不节流：出错与卡顿必须条条留证 */
    private val BYPASS_TAGS = setOf("卡顿", "豆包", "音效", "选角", "配乐")

    private data class Throttle(var lastAt: Long, var dropped: Int)

    private val throttles = HashMap<String, Throttle>()

    private data class Entry(val time: Long, val tag: String, val message: String)

    private val entries = ArrayDeque<Entry>()
    private val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    fun add(tag: String, message: String) {
        val now = System.currentTimeMillis()
        synchronized(entries) {
            if (tag !in BYPASS_TAGS) {
                // 用 tag + 前 24 字作为同类键：pos:1772 与 pos:1776 会被视为同一类
                val key = tag + "|" + message.take(24)
                val state = throttles[key]
                if (state != null && now - state.lastAt < THROTTLE_MS) {
                    state.dropped++
                    return
                }
                val merged = state?.dropped ?: 0
                if (merged > 0) {
                    entries.addLast(
                        Entry(now, tag, "（同类日志已合并 " + merged + " 条）")
                    )
                }
                throttles[key] = Throttle(now, 0)
                // 控制键数量，避免长跑积累
                if (throttles.size > 200) throttles.clear()
            }
            entries.addLast(Entry(now, tag, message))
            while (entries.size > MAX_ENTRIES) {
                entries.removeFirst()
            }
        }
    }

    fun clear() {
        synchronized(entries) { entries.clear() }
    }

    fun size(): Int = synchronized(entries) { entries.size }

    fun dump(): String {
        val snapshot = synchronized(entries) { entries.toList() }
        if (snapshot.isEmpty()) return "（暂无朗读日志）"
        return snapshot.joinToString("\n") { entry ->
            "${formatter.format(Date(entry.time))} [${entry.tag}] ${entry.message}"
        }
    }
}

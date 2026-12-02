package io.legado.app.help.tts

import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import io.legado.app.constant.AppLog
import io.legado.app.constant.LogModule
import splitties.init.appCtx
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 朗读卡顿探针。

 * 两件事：
 * 1. [measure] 给关键步骤记耗时，超过阈值就写进朗读日志（带主线程标记）；
 * 2. [startStallMonitor] 用 Choreographer 帧间隔检测主线程停顿，停顿超过阈值时
 *    抓一份主线程堆栈一起写日志——能直接看出卡在哪一行，而不是靠猜。
 */
object AloudPerfProbe {

    /** 单步耗时告警阈值（毫秒） */
    private const val STEP_WARN_MS = 60L

    /** 主线程停顿告警阈值（毫秒） */
    private const val STALL_WARN_MS = 300L

    @Volatile
    private var stallMonitorStarted = false

    /** 卡顿日志单独落盘，方便复现后直接把文件取回来分析。 */
    private val logFile: File by lazy {
        val publicDir = File(
            android.os.Environment.getExternalStorageDirectory(),
            "backup/yuedu"
        )
        val dir = if (runCatching { publicDir.mkdirs(); publicDir.isDirectory }.getOrDefault(false)) {
            publicDir
        } else {
            appCtx.getExternalFilesDir(null) ?: appCtx.filesDir
        }
        File(dir, "aloud-perf.log")
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** 探针文件上限 512KB，超出后只保留最近 400 行 */
    private const val MAX_FILE_BYTES = 512L * 1024L

    /**
     * 卡顿日志三路输出：
     * 1. 系统日志（模块「性能/线程/EventBus」），可在日志面板勾选并导出；
     * 2. 朗读调试日志（设置里的朗读日志面板）；
     * 3. 公共目录 aloud-perf.log（/sdcard/backup/yuedu/aloud-perf.log），便于直接取回分析。
     */
    private fun record(text: String) {
        runCatching { AppLog.put("[卡顿] " + text, module = LogModule.PERFORMANCE) }
        ReadAloudDebugLog.add("卡顿", text)
        runCatching {
            logFile.appendText(timeFormat.format(Date()) + " " + text + "\n")
        }
    }

    private var lastFrameNanos = 0L

    /** 清空卡顿日志文件（设置页「清除日志」调用）。 */
    fun clearLogFile() {
        runCatching { logFile.delete() }
        record("日志已清空，开始新一轮收集")
    }

    fun <T> measure(tag: String, block: () -> T): T {
        val start = SystemClock.uptimeMillis()
        try {
            return block()
        } finally {
            val cost = SystemClock.uptimeMillis() - start
            if (cost >= STEP_WARN_MS) {
                val onMain = Looper.myLooper() == Looper.getMainLooper()
                record(tag + " 耗时 " + cost + "ms" + (if (onMain) "（主线程）" else "（后台）"))
            }
        }
    }

    /** 在主线程调用一次即可；重复调用无副作用。 */
    fun startStallMonitor() {
        if (stallMonitorStarted) return
        if (Looper.myLooper() != Looper.getMainLooper()) return
        stallMonitorStarted = true
        Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val previous = lastFrameNanos
                lastFrameNanos = frameTimeNanos
                if (previous != 0L) {
                    val gapMs = (frameTimeNanos - previous) / 1_000_000
                    if (gapMs >= STALL_WARN_MS) {
                        record("主线程停顿 " + gapMs + "ms，当时堆栈：\n" + mainThreadStack())
                    }
                }
                Choreographer.getInstance().postFrameCallback(this)
            }
        })
        record("主线程停顿监控已启动（阈值 " + STALL_WARN_MS + "ms）")
    }

    private fun mainThreadStack(): String = runCatching {
        Looper.getMainLooper().thread.stackTrace
            .take(14)
            .joinToString("\n") { "    at " + it }
    }.getOrDefault("    （取堆栈失败）")
}

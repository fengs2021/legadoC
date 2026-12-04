package io.legado.app.help.proxy

import io.legado.app.constant.AppLog
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.tts.ReadAloudDebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import splitties.init.appCtx
import java.io.File

/**
 * 内建 mihomo 内核。

 * 内核以 `libmihomo.so` 随包，安装时解压到 nativeLibraryDir —— 这是 Android 10+ 唯一允许
 * 执行可执行文件的目录（app 私有目录会被 SELinux 拒绝 execve）。
 * 启动方式是普通子进程：`libmihomo.so -d <工作目录> -f <配置>`，监听本地 mixed-port。
 */
object MihomoCore {

    private const val BINARY_NAME = "libmihomo.so"
    const val MIXED_PORT = 7890
    private const val CONTROLLER_PORT = 9090

    @Volatile
    private var process: Process? = null

    val isRunning: Boolean
        get() = process?.isAlive == true

    private fun workDir(): File = File(appCtx.filesDir, "mihomo").apply { mkdirs() }

    fun configFile(): File = File(workDir(), "config.yaml")

    private fun binary(): File = File(appCtx.applicationInfo.nativeLibraryDir, BINARY_NAME)

    /** 拉订阅并生成配置；返回配置文件。 */
    suspend fun updateConfig(subscriptionUrl: String): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(subscriptionUrl.isNotBlank()) { "订阅地址为空" }
                val request = Request.Builder().url(subscriptionUrl).get().build()
                val body = okHttpClient.newCall(request).execute().use { response ->
                    require(response.isSuccessful) { "订阅下载失败 HTTP " + response.code }
                    response.body?.string().orEmpty()
                }
                require(body.isNotBlank()) { "订阅内容为空" }
                configFile().writeText(mergeConfig(body), Charsets.UTF_8)
                ReadAloudDebugLog.add("代理", "订阅已更新：" + configFile().length() + " 字节")
                configFile()
            }.onFailure {
                AppLog.put("mihomo 订阅更新失败\n" + it.localizedMessage, it)
            }
        }

    /**
     * 端口与控制端口统一成内置约定值，其余（规则、代理组）原样保留。
     * 先删订阅自带的同名键再追加，避免重复键导致 YAML 解析失败。
     */
    private fun mergeConfig(raw: String): String {
        val dropKeys = setOf(
            "mixed-port", "port", "socks-port", "redir-port", "tproxy-port",
            "external-controller", "external-ui", "allow-lan", "bind-address",
            "mode", "log-level", "ipv6", "secret"
        )
        val kept = raw.lineSequence().filterNot { line ->
            val trimmed = line.trimStart()
            dropKeys.any { key -> trimmed.startsWith(key + ":") }
        }.toMutableList()
        kept.add("")
        kept.add("# ---- 阅读C 内建内核覆盖项 ----")
        kept.add("mixed-port: " + MIXED_PORT)
        kept.add("allow-lan: false")
        kept.add("bind-address: 127.0.0.1")
        kept.add("mode: rule")
        kept.add("log-level: warning")
        kept.add("ipv6: false")
        kept.add("external-controller: 127.0.0.1:" + CONTROLLER_PORT)
        return kept.joinToString("\n")
    }

    /** 启动内核；已有实例先停掉。 */
    fun start(): Result<Unit> = runCatching {
        val bin = binary()
        require(bin.isFile) { "内核文件缺失：" + bin.absolutePath }
        val config = configFile()
        require(config.isFile && config.length() > 0) { "还没有配置，请先更新订阅" }
        stop()
        val started = ProcessBuilder(
            bin.absolutePath,
            "-d", workDir().absolutePath,
            "-f", config.absolutePath
        )
            .directory(workDir())
            .redirectErrorStream(true)
            .start()
        process = started
        AppConfig.proxyUrl = "http://127.0.0.1:" + MIXED_PORT
        AppConfig.proxyEnabled = true
        ReadAloudDebugLog.add("代理", "内核已启动，本地端口 " + MIXED_PORT)
        drainOutput(started)
    }.onFailure {
        AppLog.put("mihomo 启动失败\n" + it.localizedMessage, it)
    }

    /** 后台读走内核输出，避免管道写满把子进程卡死。 */
    private fun drainOutput(target: Process) {
        Thread({
            runCatching {
                target.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotBlank()) ReadAloudDebugLog.add("代理内核", line)
                    }
                }
            }
        }, "mihomo-log").apply { isDaemon = true }.start()
    }

    fun stop() {
        val running = process ?: return
        runCatching { running.destroy() }
        runCatching { running.waitFor() }
        process = null
        ReadAloudDebugLog.add("代理", "内核已停止")
    }
}

package io.legado.app.help.sound

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import io.legado.app.constant.AppLog
import io.legado.app.help.config.AppConfig
import io.legado.app.help.tts.ReadAloudDebugLog
import splitties.init.appCtx
import java.io.File

/**
 * 音效与音乐的落盘位置。
 *
 * 优先级：系统文件夹选择器选定的目录 → 用户填写的绝对路径 → 公共下载目录 → 应用私有目录。
 * 选定目录在重装应用后依然保留文件；私有目录只是最后兜底，并在朗读日志里明说。
 */
object AloudSoundPaths {

    const val DEFAULT_RELATIVE = "Download/yuedu/aloudSound"
    private const val PROBE_NAME = ".write_probe"

    @Volatile
    private var resolved: File? = null

    data class Status(val path: String, val writable: Boolean, val fromPicker: Boolean)

    @Synchronized
    fun root(): File {
        resolved?.let { return it }
        val candidates = buildList {
            treePath()?.let { add(it to true) }
            val custom = AppConfig.aloudSoundRootDir
            if (custom.isNotBlank()) add(File(custom) to false)
            add(File(Environment.getExternalStorageDirectory(), DEFAULT_RELATIVE) to false)
            add(File(appCtx.filesDir, "aloudSound") to false)
        }
        var picked = candidates.last()
        var pickedWritable = false
        for ((dir, fromPicker) in candidates) {
            if (writable(dir)) {
                picked = dir to fromPicker
                pickedWritable = true
                break
            }
        }
        picked.first.mkdirs()
        resolved = picked.first
        ReadAloudDebugLog.add(
            "音效",
            "存储目录：" + picked.first.absolutePath +
                (if (pickedWritable) "（可写）" else "（不可写，已回退私有目录）")
        )
        return picked.first
    }

    /** 当前生效目录与可写状态，供设置页展示。 */
    fun status(): Status {
        val dir = root()
        val fromPicker = treePath()?.absolutePath == dir.absolutePath
        return Status(dir.absolutePath, writable(dir), fromPicker)
    }

    fun invalidate() {
        resolved = null
        // 换了目录，已下载文件清单失效；下次朗读前会由下载流程或挂载重建
        SoundFileCache.invalidate()
    }

    /** 把 SAF tree uri 还原成真实路径：primary 映射到主存储，其他卷映射到 /storage/<卷>。 */
    fun treePath(): File? = treeUriToPath(AppConfig.aloudSoundTreeUri)

    fun treeUriToPath(raw: String): File? {
        if (raw.isBlank()) return null
        return runCatching {
            val uri = Uri.parse(raw)
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val parts = docId.split(":")
            val volume = parts.getOrNull(0).orEmpty()
            val relative = parts.getOrNull(1).orEmpty()
            val base = when {
                volume.equals("primary", true) -> Environment.getExternalStorageDirectory()
                volume.isBlank() -> return null
                else -> File("/storage", volume)
            }
            File(base, relative)
        }.onFailure { AppLog.put("音效目录解析失败", it) }.getOrNull()
    }

    /**
     * 背景音乐根目录：用户单独选的目录优先，其次显式配置的路径，最后回退到音效目录下的 music。
     * 音乐与音效是两套素材，目录也允许分开。
     */
    @Volatile
    private var bgmResolved: File? = null

    fun bgmRoot(): File {
        bgmResolved?.let { return it }
        val candidates = buildList {
            bgmTreePath()?.let { add(it) }
            val custom = AppConfig.aloudBgmDirPath
            if (custom.isNotBlank()) add(File(custom))
            add(File(root(), "music"))
        }
        var picked = candidates.last()
        for (dir in candidates) {
            if (writable(dir)) {
                picked = dir
                break
            }
        }
        picked.mkdirs()
        bgmResolved = picked
        ReadAloudDebugLog.add("配乐", "音乐目录：" + picked.absolutePath)
        return picked
    }

    /** 从音乐目录的 tree uri 还原真实路径。 */
    fun bgmTreePath(): File? = treeUriToPath(AppConfig.aloudBgmTreeUri)

    fun invalidateBgm() {
        bgmResolved = null
    }

    fun packsDir(): File = File(root(), "packs").apply { mkdirs() }
    fun timelinesDir(): File = File(root(), "timelines").apply { mkdirs() }
    fun libraryDir(): File = File(root(), "lib").apply { mkdirs() }
    fun promptFile(): File = File(root(), "prompts.json")
    fun bookDir(bookUrl: String): File =
        File(root(), "book/" + bookUrl.hashCode().toUInt().toString(16)).apply { mkdirs() }

    fun writable(dir: File): Boolean = runCatching {
        dir.mkdirs()
        if (!dir.isDirectory) return@runCatching false
        val probe = File(dir, PROBE_NAME)
        probe.writeText("1")
        probe.delete()
        true
    }.getOrDefault(false)

    /**
     * 把旧私有目录里已下载的内容搬到当前根目录，只补缺、不覆盖。
     * 切换目录后调用一次，避免用户重新下载已有素材。
     */
    @Volatile
    private var migrating = false

    fun migrateFromPrivate() {
        if (migrating) return
        val legacy = File(appCtx.filesDir, "aloudSound")
        if (!legacy.isDirectory) return
        migrating = true
        try {
            migrateInternal(legacy)
        } finally {
            migrating = false
        }
    }

    private fun migrateInternal(legacy: File) {
        val target = root()
        if (target.absolutePath == legacy.absolutePath) return
        runCatching {
            var copied = 0
            legacy.walkTopDown().filter { it.isFile }.forEach { src ->
                val destination = File(target, src.relativeTo(legacy).path)
                if (destination.exists()) return@forEach
                destination.parentFile?.mkdirs()
                runCatching {
                    src.copyTo(destination, overwrite = false)
                    copied += 1
                }
            }
            if (copied > 0) {
                ReadAloudDebugLog.add("音效", "已迁移 " + copied + " 个旧文件到 " + target.absolutePath)
            }
        }.onFailure { AppLog.put("音效目录迁移失败", it) }
    }
}

package io.legado.app.help.sound

import io.legado.app.constant.AppLog
import io.legado.app.utils.GSON
import splitties.init.appCtx
import java.io.File

/**
 * 已下载音效文件清单的磁盘缓存。

 * 音效库有 8856 个条目，逐个 stat 判断是否已下载要几秒；这件事以前挂在「点朗读」的路径上，
 * 表现就是首次朗读卡顿甚至卡回主页。现在改为：
 *   - 朗读时只读这份清单（几十 KB JSON），直接拼出 File，**不做任何 stat**；
 *   - 只有「下载完成」和「切换音效目录」时重新扫一次并覆写清单。
 */
object SoundFileCache {

    private const val DIR_NAME = "soundCache"
    private const val FILE_NAME = "soundFiles.json"
    private const val VERSION = 1

    @Volatile
    private var snapshotCache: Map<String, List<String>>? = null

    @Volatile
    private var loadTried = false

    private fun cacheFile(): File =
        File(appCtx.filesDir, DIR_NAME).apply { mkdirs() }.resolve(FILE_NAME)

    /** 读清单；返回 null 表示还没有缓存（需要扫一次）。 */
    @Synchronized
    fun snapshot(): Map<String, List<String>>? {
        snapshotCache?.let { return it }
        if (loadTried) return snapshotCache
        loadTried = true
        val file = cacheFile()
        if (!file.isFile || file.length() <= 0) return null
        val parsed = runCatching {
            GSON.fromJson(file.readText(Charsets.UTF_8), CacheData::class.java)
        }.onFailure { AppLog.put("音效文件缓存读取失败", it) }.getOrNull()
        if (parsed == null || parsed.version != VERSION) {
            runCatching { file.delete() }
            return null
        }
        snapshotCache = parsed.packs.orEmpty()
        return snapshotCache
    }

    /** 覆写清单（下载完成 / 目录变更后调用）。 */
    fun save(packs: Map<String, List<String>>) {
        snapshotCache = packs
        loadTried = true
        runCatching {
            cacheFile().writeText(GSON.toJson(CacheData(VERSION, packs)), Charsets.UTF_8)
        }.onFailure { AppLog.put("音效文件缓存写入失败", it) }
    }

    fun invalidate() {
        snapshotCache = null
        loadTried = false
        runCatching { cacheFile().delete() }
    }

    data class CacheData(
        val version: Int = VERSION,
        val packs: Map<String, List<String>> = emptyMap()
    )
}

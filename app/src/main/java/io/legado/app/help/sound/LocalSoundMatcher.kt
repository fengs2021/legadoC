package io.legado.app.help.sound

import io.legado.app.help.tts.ReadAloudDebugLog
import java.io.File

/**
 * 本地音效匹配：不依赖 AI 的兜底通道。

 * AI 未配置、请求失败、或时间线还没生成时，用音效库自带的关键词做倒排匹配，
 * 保证「音效开关打开 + 音效包已下载」就能听到声音。
 *
 * 匹配方式：把段落切成单字与双字，查「关键词 → 音效」倒排表，
 * 命中字数最多的条目胜出；每段最多 1 个，并有全局冷却，避免刷屏。
 */
class LocalSoundMatcher {

    private var keywordIndex: Map<String, List<SoundLibraryIndex.Entry>> = emptyMap()
    /** 音效名 → 本地文件（只在已下载的包里找） */
    private var fileIndex: Map<String, File> = emptyMap()
    private var lastAnyPlayAt = 0L
    private val lastPlayByKey = HashMap<String, Long>()

    val isReady: Boolean get() = keywordIndex.isNotEmpty() && fileIndex.isNotEmpty()

    /**
     * 索引构建一次即可复用。
     *
     * 之前每次挂载朗读都会重跑：遍历 8856 条音效索引 + 对每个候选文件 stat + 构造上千键的
     * 倒排表。虽然跑在 IO 线程，但 CPU 与内存分配会与主线程抢资源，表现就是「点朗读卡一下」。
     */
    @Volatile
    private var built = false

    fun build() {
        if (built && !indexDirty) return
        // 没有文件清单就直接放弃本次构建：扫描只在「下载完成 / 切换目录」时做，
        // 朗读路径上绝不做盘扫描（那会让首次点朗读卡死）。
        if (SoundFileCache.snapshot() == null) {
            ReadAloudDebugLog.add(TAG, "文件清单尚未就绪，本次不建索引")
            return
        }
        val entries = SoundLibraryIndex.entries()
        val files = buildFileIndex()
        if (entries.isEmpty() || files.isEmpty()) {
            ReadAloudDebugLog.add(
                TAG,
                "本地匹配不可用：索引 " + entries.size + " 条，已下载可匹配文件 " + files.size + " 个"
            )
            keywordIndex = emptyMap()
            fileIndex = emptyMap()
            built = true
            return
        }
        val index = HashMap<String, MutableList<SoundLibraryIndex.Entry>>()
        entries.forEach { entry ->
            val entryKey = SoundPackManager.nameKey(entry.name)
            if (!files.containsKey(entryKey)) return@forEach
            val keys = HashSet<String>()
            keys.add(entryKey)
            entry.keywords.forEach { keyword ->
                if (keyword.isNotBlank()) keys.add(keyword)
            }
            keys.forEach { key ->
                index.getOrPut(key) { mutableListOf() }.add(entry)
            }
        }
        keywordIndex = index
        fileIndex = files
        ReadAloudDebugLog.add(
            TAG,
            "本地匹配就绪：音效 " + files.size + " 个，关键词 " + index.size + " 条"
        )
        built = true
        indexDirty = false
    }

    /**
     * 直接复用 [SoundPackManager] 的名字索引（它已经走磁盘清单，零 stat）。
     * 以前这里自己再扫一遍全部条目，等于把同一件事做了两次。
     */
    private fun buildFileIndex(): Map<String, File> = SoundPackManager.filesByName()

    /** 返回本段应当播放的音效文件；没有合适的不返回。 */
    fun match(text: String): Pair<File, String>? {
        if (text.isBlank() || !isReady) return null
        val now = System.currentTimeMillis()
        // 只限制过密的连续触发，不再做「整段全局 6 秒」的一刀切；
        // 同一个音效单独冷却，避免同一场景反复响同一个声音。
        if (now - lastAnyPlayAt < MIN_INTERVAL_MS) return null
        val hits = HashMap<String, Int>()
        val chars = text.length
        var i = 0
        while (i < chars) {
            val ch = text[i]
            if (ch in STOP) { i++; continue }
            // 关键词库里绝大多数是 2 字词，但也有近 6000 条 3~19 字的长词；
            // 只查 1~2 字会让这些长词永远匹配不到，命中率被严重压低。
            // 扩大到 10 字，覆盖绝大多数长关键词，同时控制单段扫描成本。
            for (len in 1..MAX_KEYWORD_LEN) {
                if (i + len > chars) break
                val candidate = text.substring(i, i + len)
                val names = keywordIndex[candidate] ?: continue
                // 长词更有指向性，权重随长度提高
                val weight = if (len >= 4) 4 else if (len == 3) 3 else if (len == 2) 2 else 1
                names.forEach { hit ->
                    val key = SoundPackManager.nameKey(hit.name)
                    hits[key] = (hits[key] ?: 0) + weight
                }
            }
            i++
        }
        if (hits.isEmpty()) return null
        val best = hits.entries
            .filter { it.value >= MIN_SCORE }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key.length })
            .firstOrNull() ?: return null
        val lastSame = lastPlayByKey[best.key] ?: 0L
        if (now - lastSame < SAME_EFFECT_COOLDOWN_MS) return null
        val file = fileIndex[best.key] ?: return null
        lastAnyPlayAt = now
        lastPlayByKey[best.key] = now
        ReadAloudDebugLog.add(TAG, "本地命中：" + best.key + "（得分 " + best.value + "）" + file.name)
        return file to best.key
    }

    fun reset() {
        lastAnyPlayAt = 0L
        lastPlayByKey.clear()
    }

    companion object {
        const val TAG = "音效"
        const val MIN_INTERVAL_MS = 900L
        const val SAME_EFFECT_COOLDOWN_MS = 5500L
        /** 命中阈值从 3 降到 2：两个字的精准关键词也能触发，再靠同音效冷却防刷屏。 */
        const val MIN_SCORE = 2

        /** 关键词最长长度：库里最长 19 字，取 10 字兼顾覆盖与扫描成本 */
        const val MAX_KEYWORD_LEN = 10
        val STOP: Set<Char> = "的了是一不有着我你他她它们在这那上下中大小多少个把被让给对从向到过还很就都要会能可所只又再".toSet()

        /** 音效包内容变化（下载完成 / 目录切换）时置脏，所有实例下次都会重建索引。 */
        @Volatile
        private var indexDirty = true

        fun markDirty() {
            indexDirty = true
        }
    }
}

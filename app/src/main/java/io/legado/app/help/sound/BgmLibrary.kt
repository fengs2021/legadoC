package io.legado.app.help.sound

import io.legado.app.help.tts.ReadAloudDebugLog
import java.io.File

/**
 * 背景音乐库：扫描用户指定的音乐目录。

 * 音乐命名约定是 `题材_场景_情绪_序号`，例如 `恐怖_地狱_压迫_001.mp3`；
 * 这三个维度直接进 AI 提示词，模型不必听音频就能按「题材/场景/情绪」选曲。
 */
object BgmLibrary {

    data class Entry(
        val file: File,
        /** 不含扩展名的文件名，切曲与返回值都用它 */
        val name: String,
        val theme: String,
        val scene: String,
        val mood: String
    ) {
        /** 给 AI 看的描述：题材 / 场景 / 情绪 */
        val describe: String
            get() = listOf(theme, scene, mood).filter { it.isNotBlank() }.joinToString("/")
    }

    private val AUDIO_EXT = setOf("mp3", "wav", "flac", "m4a", "aac", "ogg", "opus")

    @Volatile
    private var cached: List<Entry>? = null

    fun entries(): List<Entry> {
        cached?.let { return it }
        val root = AloudSoundPaths.bgmRoot()
        val list = runCatching {
            root.walkTopDown()
                .filter { it.isFile && it.extension.lowercase() in AUDIO_EXT }
                .map { parse(it) }
                .sortedBy { it.name }
                .toList()
        }.getOrDefault(emptyList())
        cached = list
        ReadAloudDebugLog.add(
            "配乐",
            "音乐库：" + root.absolutePath + " 共 " + list.size + " 首" +
                (if (list.isEmpty()) "（目录为空，请把音乐文件放进去或换个目录）" else "")
        )
        return list
    }

    private fun parse(file: File): Entry {
        val bare = file.name.substringBeforeLast('.')
        val parts = bare.split('_')
        return Entry(
            file = file,
            name = bare,
            theme = parts.getOrNull(0).orEmpty(),
            scene = parts.getOrNull(1).orEmpty(),
            mood = parts.getOrNull(2).orEmpty()
        )
    }

    fun names(): List<String> = entries().map { it.name }

    /** 按名字（不含扩展名）取文件，做去空格/大小写归一。 */
    fun findByName(name: String): File? {
        val key = name.trim().substringBeforeLast('.')
        if (key.isEmpty()) return null
        entries().firstOrNull { it.name == key }?.let { return it.file }
        return entries().firstOrNull { it.name.equals(key, true) }?.file
    }

    /** 供 AI 提示词使用的候选清单：名字 + 维度描述。 */
    fun promptCandidates(limit: Int = 400): List<String> =
        entries().take(limit).map { entry ->
            if (entry.describe.isBlank()) entry.name else entry.name + "  [" + entry.describe + "]"
        }

    fun refresh() {
        cached = null
    }
}

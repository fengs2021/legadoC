package io.legado.app.help.sound

import io.legado.app.constant.AppLog
import io.legado.app.help.config.AppConfig
import io.legado.app.help.tts.ReadAloudDebugLog
import java.util.concurrent.ConcurrentHashMap

/**
 * 音效规则引擎：把替换规则链跑在朗读文本上，再从中抽出音效标记。

 * 输入一段正文，输出两样东西：
 * 1. 去掉 `(音效名音效)` 标记后的可朗读文本；
 * 2. 每个音效的触发位置（相对净化后文本的字符偏移）与音效名。
 *
 * 位置直接就是字符偏移，所以播放侧只要跟着 TTS 的字符进度走即可，天然对齐。
 */
object SoundRuleEngine {

    /** 音效标记：(名字音效)，名字长度受限，避免把整句吞进去 */
    private val markerRegex = Regex("\\(([^()（）\\r\\n]{1,24}?)音效\\)")

    /** 标题指令标记：「衔接标题」规则用它标出章节标题，标题本身不该念出来 */
    private const val TITLE_MARK = "<<标题>>"
    private val compiledCache = ConcurrentHashMap<String, Regex>()

    /**
     * 每条规则的字面量关键字（从正则里抽最长的几段中文/字母数字）。
     * 段落里一个都不出现时直接跳过该规则——973 条规则逐个跑正则是首次朗读卡 700ms 的主因，
     * 预筛后绝大多数规则一次字符串查找就能排除。
     */
    private val quickKeyCache = ConcurrentHashMap<String, List<String>>()

    data class EffectCue(val offset: Int, val effectName: String)

    data class Result(
        val text: String,
        val cues: List<EffectCue>,
        /** 实际生效的规则条数，便于日志判断规则是否真的加载了 */
        val appliedRules: Int = 0
    )

    /** 当前档位实际会加载的规则源。 */
    private fun sourcesFor(mode: SoundRuleMode): List<SoundRuleSource> = when (mode) {
        SoundRuleMode.OFF -> emptyList()
        SoundRuleMode.NORMAL -> listOf(SoundRuleSource.BASIC)
        SoundRuleMode.ALL -> listOf(SoundRuleSource.LINK, SoundRuleSource.BASIC)
    }

    val isAvailable: Boolean
        get() = runCatching {
            sourcesFor(currentMode()).any { SoundRuleStore.enabledRules(it).isNotEmpty() }
        }.getOrDefault(false)

    fun currentMode(): SoundRuleMode =
        runCatching { SoundRuleMode.of(AppConfig.aloudSoundRuleMode) }.getOrDefault(SoundRuleMode.OFF)

    /**
     * 按档位处理一段文本：
     * 关闭直接原样返回；普通音效只跑 BASIC；全部音效跑 LINK + BASIC（衔接规则要在普通规则之后生效）。
     */
    fun apply(text: String, mode: SoundRuleMode = currentMode()): Result {
        if (text.isBlank()) return Result(text, emptyList())
        val sources = sourcesFor(mode)
        if (sources.isEmpty()) return Result(text, emptyList())
        val rules = buildList {
            sources.forEach { addAll(SoundRuleStore.enabledRules(it)) }
        }
        return apply(text, rules)
    }

    fun apply(text: String, rules: List<SoundRule>): Result {
        if (text.isBlank() || rules.isEmpty()) return Result(text, emptyList())
        var current = text
        var applied = 0
        rules.forEach { rule ->
            if (rule.pattern.isBlank()) return@forEach
            // 字面量预筛：段落里不含规则里的任何固定片段就跳过，省掉一次正则执行
            val keys = quickKeys(rule.pattern)
            if (keys.isNotEmpty() && keys.none { current.contains(it, ignoreCase = true) }) {
                return@forEach
            }
            val startedAt = System.currentTimeMillis();
            val replaced = runCatching {
                if (rule.isRegex) {
                    val regex = compiledCache.getOrPut(rule.pattern) { Regex(rule.pattern) }
                    regex.replace(current, rule.replacement)
                } else {
                    current.replace(rule.pattern, rule.replacement)
                }
            }.onFailure {
                AppLog.put("音效规则执行失败：" + rule.name, it)
            }.getOrNull() ?: current
            val cost = System.currentTimeMillis() - startedAt
            if (cost > 300) {
                ReadAloudDebugLog.add("音效", "规则过慢(" + cost + "ms)：" + rule.name)
            }
            if (replaced !== current) applied += 1
            current = replaced
        }
        // 规则会给章节标题包上 <<标题>> 指令，标题不参与朗读，先整段剥掉
        val stripped = stripTitleSegments(current)
        if (stripped.length != current.length) {
            ReadAloudDebugLog.add(
                "音效",
                "去除标题指令标记：删除 " + (current.length - stripped.length) + " 个字符（标题仍朗读）"
            )
        }
        val extracted = extract(stripped)
        return Result(extracted.text, extracted.cues, applied)
    }

    /**
     * 只删掉 `<<标题>>` 指令标记本身，标题文本要照常朗读。
     *
     * 衔接标题规则产出的形状是：
     * `(衔接标题音效)，“<<标题>>第X章 标题”(衔接正文音效)`
     * 这里去掉指令后剩下 `，“第X章 标题”`，标题会被正常合成；
     * 两个音效标记留给 extract 变成转场音效。
     */
    private fun stripTitleSegments(text: String): String =
        text.replace(TITLE_MARK, "")

    private fun quickKeys(pattern: String): List<String> =
        quickKeyCache.getOrPut(pattern) {
            runCatching {
                Regex("[\\u4e00-\\u9fa5A-Za-z0-9]{2,}")
                    .findAll(pattern)
                    .map { it.value }
                    .sortedByDescending { it.length }
                    .take(4)
                    .toList()
            }.getOrDefault(emptyList())
        }

    /** 后台预热当前档位规则的正则，避免首次朗读时集中编译。 */
    fun warmUpRules() {
        val mode = currentMode()
        if (mode == SoundRuleMode.OFF) return
        sourcesFor(mode).forEach { source ->
            SoundRuleStore.enabledRules(source).forEach { rule ->
                if (rule.isRegex && rule.pattern.isNotBlank()) {
                    runCatching {
                        compiledCache.getOrPut(rule.pattern) { Regex(rule.pattern) }
                    }
                }
                quickKeys(rule.pattern)
            }
        }
        ReadAloudDebugLog.add("音效", "规则预热完成：正则 " + compiledCache.size + " 条")
    }

    /** 抽出标记并删除它们，同时把位置换算成删除后的偏移。 */
    private fun extract(text: String): Result {
        val matches = markerRegex.findAll(text).toList()
        if (matches.isEmpty()) return Result(text, emptyList())
        val builder = StringBuilder(text.length)
        val cues = mutableListOf<EffectCue>()
        var cursor = 0
        var removed = 0
        matches.forEach { match ->
            builder.append(text, cursor, match.range.first)
            val name = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (name.isNotEmpty()) {
                val offset = (match.range.first - removed).coerceAtLeast(0)
                cues += EffectCue(offset, name)
            }
            cursor = match.range.last + 1
            removed += match.range.last - match.range.first + 1
        }
        builder.append(text, cursor, text.length)
        return Result(builder.toString(), cues)
    }

    fun invalidate() {
        compiledCache.clear()
    }
}

package io.legado.app.help.sound

import io.legado.app.constant.AppLog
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
    private val compiledCache = ConcurrentHashMap<String, Regex>()

    data class EffectCue(val offset: Int, val effectName: String)

    data class Result(
        val text: String,
        val cues: List<EffectCue>,
        /** 实际生效的规则条数，便于日志判断规则是否真的加载了 */
        val appliedRules: Int = 0
    )

    val isAvailable: Boolean
        get() = runCatching {
            SoundRuleStore.enabledRules(SoundRuleSource.BASIC).isNotEmpty() ||
                SoundRuleStore.enabledRules(SoundRuleSource.LINK).isNotEmpty()
        }.getOrDefault(false)

    /** 用内置的普通音效 + 衔接音效规则处理一段文本。 */
    fun apply(text: String): Result {
        if (text.isBlank()) return Result(text, emptyList())
        val rules = buildList {
            addAll(SoundRuleStore.enabledRules(SoundRuleSource.LINK))
            addAll(SoundRuleStore.enabledRules(SoundRuleSource.BASIC))
        }
        return apply(text, rules)
    }

    fun apply(text: String, rules: List<SoundRule>): Result {
        if (text.isBlank() || rules.isEmpty()) return Result(text, emptyList())
        var current = text
        var applied = 0
        rules.forEach { rule ->
            if (rule.pattern.isBlank()) return@forEach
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
        val extracted = extract(current)
        return Result(extracted.text, extracted.cues, applied)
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

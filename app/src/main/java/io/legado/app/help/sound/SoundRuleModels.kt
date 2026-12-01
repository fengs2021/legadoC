package io.legado.app.help.sound

import com.google.gson.annotations.SerializedName

/**
 * 音效替换规则：与 Z 阅读一致的模型。

 * 音效不是靠「关键词命中就播」，而是**先把标记写进正文**：
 * 规则命中后把文本替换成 `... (烟尘起落音效) ...`，朗读时引擎识别这个标记，
 * 按标记在正文中的字符位置播放音效，标记本身不念出来。
 * 这样音效位置天然跟随 TTS 进度，不依赖任何额外时间轴。
 */
data class SoundRule(
    @SerializedName("id") val id: Long = 0,
    @SerializedName("groupId") val groupId: Long = 0,
    @SerializedName("name") val name: String = "",
    @SerializedName("isEnabled") val enabled: Boolean = true,
    @SerializedName("isRegex") val isRegex: Boolean = true,
    @SerializedName("pattern") val pattern: String = "",
    @SerializedName("replacement") val replacement: String = "",
    @SerializedName("order") val order: Int = 0,
    @SerializedName("sampleText") val sampleText: String? = null
)

data class SoundRuleGroup(
    @SerializedName("id") val id: Long = 0,
    @SerializedName("name") val name: String = "",
    @SerializedName("order") val order: Int = 0,
    @SerializedName("rules") val rules: List<SoundRule> = emptyList()
) {
    val displayName: String get() = name.ifBlank { id.toString() }
}

/** 三类规则来源，与 Z 阅读的四个 tab 对应（全部是它们的并集）。 */
/**
 * 音效替换档位，与 Z 阅读一致：
 * - 关闭：完全不处理正文；
 * - 普通音效：只跑普通替换规则（sound_rules_basic.json）；
 * - 全部音效：普通规则 + 衔接规则（sound_rules_link.json），章节转场也会出声。
 */
enum class SoundRuleMode(val key: String, val title: String) {
    OFF("off", "关闭"),
    NORMAL("normal", "普通音效"),
    ALL("all", "全部音效");

    companion object {
        fun of(key: String?): SoundRuleMode =
            entries.firstOrNull { it.key == key } ?: OFF
    }
}

enum class SoundRuleSource(val assetName: String, val title: String) {
    BASIC("sound_rules_basic.json", "普通音效"),
    LINK("sound_rules_link.json", "衔接音效"),
    AI("sound_rules_ai.json", "AI音效");
}

/** AI 音效库索引的分类条目（分类/子类 + 音效名列表）。 */
data class AiEffectCategory(
    val category: String = "",
    val subCategory: String = "",
    val names: List<String> = emptyList()
) {
    val path: String get() = category + "/" + subCategory
}

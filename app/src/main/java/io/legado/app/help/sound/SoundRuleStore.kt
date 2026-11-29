package io.legado.app.help.sound

import io.legado.app.constant.AppLog
import io.legado.app.utils.GSON
import splitties.init.appCtx
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 音效替换规则的读取与状态持久化。

 * 规则正文有 4.6MB，随 APK 内置在 assets；用户实际改动的只是「启用/停用/删除」，
 * 因此这里只把状态写进用户目录的 sound_rules_state.json，不复制整份规则。
 */
object SoundRuleStore {

    private val groupCache = ConcurrentHashMap<String, List<SoundRuleGroup>>()
    private val aiCategoryCache = HashMap<String, List<AiEffectCategory>>()

    @Volatile
    private var state: RuleState? = null

    private data class RuleState(
        val disabledRules: MutableSet<Long> = mutableSetOf(),
        val disabledGroups: MutableSet<Long> = mutableSetOf(),
        val deletedRules: MutableSet<Long> = mutableSetOf(),
        val disabledAiCategories: MutableSet<String> = mutableSetOf()
    )

    private val stateFile: File get() = File(AloudSoundPaths.root(), "sound_rules_state.json")

    private fun state(): RuleState {
        state?.let { return it }
        val loaded = runCatching {
            if (!stateFile.isFile) null
            else GSON.fromJson(stateFile.readText(Charsets.UTF_8), RuleState::class.java)
        }.onFailure { AppLog.put("音效规则状态读取失败", it) }.getOrNull()
        val result = RuleState(
            disabledRules = loaded?.disabledRules ?: mutableSetOf(),
            disabledGroups = loaded?.disabledGroups ?: mutableSetOf(),
            deletedRules = loaded?.deletedRules ?: mutableSetOf(),
            disabledAiCategories = loaded?.disabledAiCategories ?: mutableSetOf()
        )
        state = result
        return result
    }

    private fun persist() {
        val current = state()
        runCatching {
            stateFile.parentFile?.mkdirs()
            stateFile.writeText(GSON.toJson(current), Charsets.UTF_8)
        }.onFailure { AppLog.put("音效规则状态保存失败", it) }
    }

    /** 读取某来源的全部分组（含启停后的状态）。 */
    fun groups(source: SoundRuleSource): List<SoundRuleGroup> {
        groupCache[source.name]?.let { return it }
        val raw = runCatching {
            appCtx.assets.open(source.assetName).use { input ->
                GSON.fromJson(input.reader(Charsets.UTF_8), Array<RawGroup>::class.java)
            }.orEmpty()
        }.onFailure { AppLog.put("音效规则读取失败：" + source.assetName, it) }
            .getOrDefault(emptyArray())
        val mapped = raw.mapNotNull { item ->
            val group = item.group ?: return@mapNotNull null
            SoundRuleGroup(
                id = group.id,
                name = group.name.orEmpty(),
                order = group.order ?: 0,
                rules = item.list.orEmpty().mapNotNull { rule ->
                    if (rule == null) return@mapNotNull null
                    SoundRule(
                        id = rule.id ?: 0,
                        groupId = rule.groupId ?: group.id,
                        name = rule.name.orEmpty(),
                        enabled = rule.isEnabled ?: true,
                        isRegex = rule.isRegex ?: true,
                        pattern = rule.pattern.orEmpty(),
                        replacement = rule.replacement.orEmpty(),
                        order = rule.order ?: 0,
                        sampleText = rule.sampleText
                    )
                }
            )
        }.sortedBy { it.order }
        groupCache[source.name] = mapped
        return mapped
    }

    /** 当前生效的规则（跳过停用、已删、所属分组停用）。 */
    fun enabledRules(source: SoundRuleSource): List<SoundRule> {
        val s = state()
        return groups(source)
            .filter { it.id !in s.disabledGroups }
            .flatMap { group -> group.rules.sortedBy { it.order } }
            .filter { it.enabled && it.id !in s.disabledRules && it.id !in s.deletedRules }
    }

    fun isRuleEnabled(source: SoundRuleSource, rule: SoundRule): Boolean {
        val s = state()
        return rule.enabled && rule.id !in s.disabledRules &&
            rule.id !in s.deletedRules && rule.groupId !in s.disabledGroups
    }

    fun isGroupEnabled(group: SoundRuleGroup): Boolean = group.id !in state().disabledGroups

    fun setRuleEnabled(ruleId: Long, enabled: Boolean) {
        val s = state()
        if (enabled) s.disabledRules.remove(ruleId) else s.disabledRules.add(ruleId)
        persist()
    }

    fun setGroupEnabled(groupId: Long, enabled: Boolean) {
        val s = state()
        if (enabled) s.disabledGroups.remove(groupId) else s.disabledGroups.add(groupId)
        persist()
    }

    fun deleteRules(ruleIds: Collection<Long>) {
        val s = state()
        s.deletedRules.addAll(ruleIds)
        persist()
    }

    fun restoreDeleted() {
        state().deletedRules.clear()
        persist()
    }

    /** AI 音效库的分类索引（分类/子类 + 音效名）。 */
    fun aiCategories(): List<AiEffectCategory> {
        aiCategoryCache[SoundRuleSource.AI.name]?.let { return it }
        val result = runCatching {
            appCtx.assets.open(SoundRuleSource.AI.assetName).use { input ->
                val root = GSON.fromJson(input.reader(Charsets.UTF_8), Map::class.java)
                    as? Map<*, *> ?: emptyMap<Any, Any>()
                buildList {
                    root.forEach { (categoryKey, subMap) ->
                        val category = categoryKey?.toString().orEmpty()
                        (subMap as? Map<*, *>)?.forEach { (subKey, names) ->
                            val subCategory = subKey?.toString().orEmpty()
                            val list = (names as? List<*>)?.mapNotNull { raw ->
                                raw?.toString()?.substringBefore('|')?.trim()
                            }.orEmpty()
                            add(AiEffectCategory(category, subCategory, list))
                        }
                    }
                }
            }
        }.onFailure { AppLog.put("AI 音效分类读取失败", it) }.getOrDefault(emptyList())
        aiCategoryCache[SoundRuleSource.AI.name] = result
        return result
    }

    fun isAiCategoryEnabled(path: String): Boolean = path !in state().disabledAiCategories

    fun setAiCategoryEnabled(path: String, enabled: Boolean) {
        val s = state()
        if (enabled) s.disabledAiCategories.remove(path) else s.disabledAiCategories.add(path)
        persist()
    }

    fun invalidate() {
        groupCache.clear()
        aiCategoryCache.clear()
        state = null
    }

    private data class RawGroup(
        val group: RawGroupMeta? = null,
        val list: List<RawRule>? = null
    )

    private data class RawGroupMeta(
        val id: Long = 0,
        val name: String? = null,
        val order: Int? = 0
    )

    private data class RawRule(
        val id: Long? = null,
        val groupId: Long? = null,
        val name: String? = null,
        val isEnabled: Boolean? = null,
        val isRegex: Boolean? = null,
        val pattern: String? = null,
        val replacement: String? = null,
        val order: Int? = null,
        val sampleText: String? = null
    )
}

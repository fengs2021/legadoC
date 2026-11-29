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
        val disabledAiCategories: MutableSet<String> = mutableSetOf(),
        /** 用户新增的规则，统一挂在自定义分组下 */
        val customRules: MutableList<SoundRule> = mutableListOf(),
        /** 用户对内置规则的编辑覆盖（按 id） */
        val overrides: MutableMap<Long, SoundRule> = mutableMapOf()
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
            disabledAiCategories = loaded?.disabledAiCategories ?: mutableSetOf(),
            customRules = loaded?.customRules ?: mutableListOf(),
            overrides = loaded?.overrides ?: mutableMapOf()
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
        val mapped0 = raw.mapNotNull { item ->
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
        val s = state()
        // 内置规则应用用户编辑覆盖
        var mapped = mapped0.map { group ->
            group.copy(
                rules = group.rules.map { rule -> s.overrides[rule.id] ?: rule }
            )
        }
        // 自定义规则单独成组，普通与全部 tab 都能看到
        if (s.customRules.isNotEmpty() &&
            (source == SoundRuleSource.BASIC)
        ) {
            mapped = mapped + SoundRuleGroup(
                id = CUSTOM_GROUP_ID,
                name = "自定义音效",
                order = Int.MAX_VALUE,
                rules = s.customRules.toList()
            )
        }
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

    /** 新增或更新一条自定义规则；返回落盘后的规则。 */
    fun saveCustomRule(rule: SoundRule): SoundRule {
        val s = state()
        val normalized = rule.copy(
            id = if (rule.id == 0L) System.currentTimeMillis() else rule.id,
            groupId = CUSTOM_GROUP_ID
        )
        val index = s.customRules.indexOfFirst { it.id == normalized.id }
        if (index >= 0) s.customRules[index] = normalized else s.customRules.add(normalized)
        persist()
        invalidate()
        return normalized
    }

    /** 编辑内置规则：存进覆盖表，不动机内正文。 */
    fun overrideRule(rule: SoundRule) {
        val s = state()
        s.overrides[rule.id] = rule
        persist()
        invalidate()
    }

    /** 删除：自定义直接移除，内置只标记删除。 */
    fun deleteRule(id: Long) {
        val s = state()
        if (s.customRules.removeAll { it.id == id }) {
            persist()
            invalidate()
            return
        }
        s.deletedRules.add(id)
        persist()
        invalidate()
    }

    fun isCustom(rule: SoundRule): Boolean =
        state().customRules.any { it.id == rule.id }

    /** 导出当前全部规则（含自定义与覆盖），格式与素材库一致，可直接回导。 */
    fun exportJson(): String {
        val s = state()
        val groups = buildList {
            addAll(groups(SoundRuleSource.LINK))
            addAll(groups(SoundRuleSource.BASIC))
        }.filter { group -> group.rules.isNotEmpty() }
        val payload = groups.map { group ->
            mapOf(
                "group" to mapOf(
                    "id" to group.id,
                    "name" to group.name,
                    "order" to group.order
                ),
                "list" to group.rules.map { rule ->
                    mapOf(
                        "id" to rule.id,
                        "groupId" to rule.groupId,
                        "name" to rule.name,
                        "isEnabled" to rule.enabled,
                        "isRegex" to rule.isRegex,
                        "pattern" to rule.pattern,
                        "replacement" to rule.replacement,
                        "order" to rule.order
                    )
                }
            )
        }
        return GSON.toJson(payload)
    }

    /** 导入：把文件里的规则并入自定义规则，不覆盖内置。返回导入条数。 */
    fun importJson(text: String): Int {
        val parsed = runCatching {
            GSON.fromJson(text, Array<RawGroup>::class.java)
        }.onFailure { AppLog.put("音效规则导入失败", it) }.getOrNull()
            ?: return 0
        val s = state()
        var count = 0
        parsed.forEach { group ->
            group.list.orEmpty().forEach { raw ->
                val pattern = raw?.pattern.orEmpty()
                if (pattern.isBlank()) return@forEach
                count += 1
                s.customRules.add(
                    SoundRule(
                        id = System.currentTimeMillis() + count,
                        groupId = CUSTOM_GROUP_ID,
                        name = raw?.name.orEmpty().ifBlank { "导入规则 $count" },
                        enabled = raw?.isEnabled ?: true,
                        isRegex = raw?.isRegex ?: true,
                        pattern = pattern,
                        replacement = raw?.replacement.orEmpty(),
                        order = raw?.order ?: count
                    )
                )
            }
        }
        if (count > 0) {
            persist()
            invalidate()
        }
        return count
    }

    const val CUSTOM_GROUP_ID = -1L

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

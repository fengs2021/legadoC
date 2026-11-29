package io.legado.app.ui.book.read.config

import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.databinding.ActivitySoundRuleManageBinding
import io.legado.app.databinding.ItemSoundRuleBinding
import io.legado.app.help.sound.SoundPackManager
import io.legado.app.help.sound.SoundRule
import io.legado.app.help.sound.SoundRuleEngine
import io.legado.app.help.sound.SoundRuleGroup
import io.legado.app.help.sound.SoundRuleSource
import io.legado.app.help.sound.SoundRuleStore
import io.legado.app.lib.theme.UiCorner
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.lib.theme.secondaryTextColor
import io.legado.app.utils.dpToPx
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 音效规则管理，界面与 Z 阅读同构：
 * 顶部搜索 + 新增 + 溢出菜单；四个分类 tab；分组可折叠并整组启停；
 * 规则行给「勾选 / 名称 / 试听 / 启停开关 / 编辑 / 更多」六个落点；
 * 底部是批量全选、反选、删除。
 */
class SoundRuleManageActivity : BaseActivity<ActivitySoundRuleManageBinding>() {

    override val binding by viewBinding(ActivitySoundRuleManageBinding::inflate)

    private var tabIndex = 0
    private var keyword = ""
    private var adapter: RuleAdapter? = null
    private val collapsed = HashSet<Long>()
    private val selected = HashSet<Long>()
    private var previewPlayer: MediaPlayer? = null

    private val tabs = listOf(
        R.string.sound_rule_tab_all to null,
        R.string.sound_rule_tab_basic to SoundRuleSource.BASIC,
        R.string.sound_rule_tab_link to SoundRuleSource.LINK,
        R.string.sound_rule_tab_ai to SoundRuleSource.AI
    )

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@registerForActivityResult
            lifecycleScope.launch {
                val count = withContext(Dispatchers.IO) {
                    runCatching {
                        val text = contentResolver.openInputStream(uri)
                            ?.bufferedReader()?.use { it.readText() }.orEmpty()
                        SoundRuleStore.importJson(text)
                    }.getOrDefault(0)
                }
                toastOnUi(getString(R.string.sound_rule_imported, count))
                refresh()
            }
        }

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            uri ?: return@registerForActivityResult
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openOutputStream(uri)
                            ?.bufferedWriter()?.use { it.write(SoundRuleStore.exportJson()) }
                        true
                    }.getOrDefault(false)
                }
                toastOnUi(
                    if (ok) R.string.sound_rule_exported else R.string.sound_rule_export_failed
                )
            }
        }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.searchView.queryHint = getString(R.string.sound_rule_search_hint)
        binding.searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean = true
            override fun onQueryTextChange(newText: String?): Boolean {
                keyword = newText.orEmpty().trim()
                refresh()
                return true
            }
        })
        binding.tvAdd.setOnClickListener { editRule(null) }
        binding.tvMore.setOnClickListener { showTopMenu() }
        binding.tvBottomMore.setOnClickListener { showTopMenu() }
        buildTabs()
        binding.rvRules.layoutManager = LinearLayoutManager(this)
        adapter = RuleAdapter().also { binding.rvRules.adapter = it }
        binding.cbAll.setOnClickListener {
            val all = visibleRules()
            if (all.isNotEmpty() && selected.size >= all.size) {
                selected.clear()
            } else {
                selected.clear()
                all.forEach { selected.add(it.id) }
            }
            refresh()
        }
        binding.btnInvert.setOnClickListener {
            visibleRules().forEach { rule ->
                if (!selected.remove(rule.id)) selected.add(rule.id)
            }
            refresh()
        }
        binding.btnDelete.setOnClickListener {
            if (selected.isEmpty()) {
                toastOnUi(R.string.sound_rule_none_selected)
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.sound_rule_delete)
                .setMessage(getString(R.string.sound_rule_delete_confirm, selected.size))
                .setPositiveButton(R.string.ok) { _, _ ->
                    selected.forEach { id -> SoundRuleStore.deleteRule(id) }
                    selected.clear()
                    SoundRuleEngine.invalidate()
                    refresh()
                    toastOnUi(R.string.sound_rule_deleted)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        refresh()
    }

    override fun onDestroy() {
        releasePreview()
        super.onDestroy()
    }

    private fun showTopMenu() {
        val options = arrayOf(
            getString(R.string.sound_rule_new),
            getString(R.string.sound_rule_import),
            getString(R.string.sound_rule_export),
            getString(R.string.sound_rule_download),
            getString(R.string.sound_rule_expand_all),
            getString(R.string.sound_rule_collapse_all),
            getString(R.string.sound_rule_restore_deleted)
        )
        AlertDialog.Builder(this)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> editRule(null)
                    1 -> importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    2 -> exportLauncher.launch("sound_rules_export.json")
                    3 -> startActivity(
                        Intent(this, io.legado.app.ui.config.ConfigActivity::class.java).apply {
                            putExtra("configTag", io.legado.app.ui.config.ConfigTag.ALOUD_CONFIG)
                        }
                    )
                    4 -> {
                        collapsed.clear(); refresh()
                    }
                    5 -> {
                        SoundRuleStore.groups(SoundRuleSource.BASIC).forEach { collapsed.add(it.id) }
                        SoundRuleStore.groups(SoundRuleSource.LINK).forEach { collapsed.add(it.id) }
                        refresh()
                    }
                    else -> {
                        SoundRuleStore.restoreDeleted()
                        SoundRuleEngine.invalidate()
                        refresh()
                        toastOnUi(R.string.sound_rule_restored)
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun buildTabs() {
        binding.llTabs.removeAllViews()
        tabs.forEachIndexed { index, (textRes, _) ->
            val chip = TextView(this).apply {
                text = getString(textRes)
                textSize = 13f
                setPadding(14.dpToPx(), 7.dpToPx(), 14.dpToPx(), 7.dpToPx())
                if (index == tabIndex) {
                    setTextColor(android.graphics.Color.WHITE)
                    background = UiCorner.dialogActionSelector(
                        accentColor, accentColor, UiCorner.actionRadius(this@SoundRuleManageActivity)
                    )
                } else {
                    setTextColor(primaryTextColor)
                    background = UiCorner.dialogActionSelector(
                        android.graphics.Color.TRANSPARENT,
                        accentColor,
                        UiCorner.actionRadius(this@SoundRuleManageActivity)
                    )
                }
                setOnClickListener {
                    tabIndex = index
                    selected.clear()
                    buildTabs()
                    refresh()
                }
                layoutParams = ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8.dpToPx() }
            }
            binding.llTabs.addView(chip)
        }
    }

    private fun visibleRules(): List<SoundRule> {
        val source = tabs[tabIndex].second
        if (source == SoundRuleSource.AI) return emptyList()
        val sources = if (source == null) {
            listOf(SoundRuleSource.LINK, SoundRuleSource.BASIC)
        } else {
            listOf(source)
        }
        return sources.flatMap { src -> SoundRuleStore.groups(src).flatMap { it.rules } }
            .filter { matches(it) }
    }

    private fun matches(rule: SoundRule): Boolean {
        if (keyword.isBlank()) return true
        return rule.name.contains(keyword, true) ||
            rule.pattern.contains(keyword, true) ||
            rule.replacement.contains(keyword, true)
    }

    private fun refresh() {
        val items = mutableListOf<RuleItem>()
        val source = tabs[tabIndex].second
        if (source == SoundRuleSource.AI) {
            binding.tvSource.text = "assets/" + SoundRuleSource.AI.assetName
            SoundRuleStore.aiCategories().forEach { category ->
                if (keyword.isNotBlank() &&
                    !category.path.contains(keyword, true) &&
                    category.names.none { it.contains(keyword, true) }
                ) return@forEach
                items += RuleItem.AiRow(category.path, category.names.size)
            }
        } else {
            val sources = if (source == null) {
                listOf(SoundRuleSource.LINK, SoundRuleSource.BASIC)
            } else {
                listOf(source)
            }
            binding.tvSource.text = sources.joinToString(" + ") { "assets/" + it.assetName }
            sources.forEach { src ->
                SoundRuleStore.groups(src).forEach { group ->
                    val rules = group.rules.filter { matches(it) }
                    if (rules.isEmpty()) return@forEach
                    items += RuleItem.GroupRow(group, rules.size, src)
                    if (group.id !in collapsed) {
                        rules.forEach { items += RuleItem.RuleRow(it) }
                    }
                }
            }
        }
        adapter?.submit(items)
        val total = visibleRules().size
        binding.tvSelected.text = getString(R.string.sound_rule_selected, selected.size, total)
        binding.cbAll.isChecked = total > 0 && selected.size >= total
    }

    private sealed class RuleItem {
        data class GroupRow(
            val group: SoundRuleGroup,
            val visibleCount: Int,
            val source: SoundRuleSource
        ) : RuleItem()

        data class RuleRow(val rule: SoundRule) : RuleItem()
        data class AiRow(val path: String, val count: Int) : RuleItem()
    }

    private inner class RuleAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var items: List<RuleItem> = emptyList()

        fun submit(list: List<RuleItem>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is RuleItem.GroupRow -> 0
            is RuleItem.RuleRow -> 1
            is RuleItem.AiRow -> 2
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val itemBinding = ItemSoundRuleBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            return Holder(itemBinding)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            (holder as Holder).bind(items[position])
        }

        private inner class Holder(
            private val item: ItemSoundRuleBinding
        ) : RecyclerView.ViewHolder(item.root) {

            fun bind(model: RuleItem) {
                item.llGroup.visibility = View.GONE
                item.llRule.visibility = View.GONE
                item.llAi.visibility = View.GONE
                when (model) {
                    is RuleItem.GroupRow -> bindGroup(model)
                    is RuleItem.RuleRow -> bindRule(model.rule)
                    is RuleItem.AiRow -> bindAi(model)
                }
            }

            private fun bindGroup(model: RuleItem.GroupRow) {
                item.llGroup.visibility = View.VISIBLE
                item.tvArrow.text = if (model.group.id in collapsed) "▸" else "▾"
                item.tvGroupName.text = model.group.displayName + "(" + model.visibleCount + ")"
                item.tvGroupName.setTextColor(primaryTextColor)
                item.cbGroup.setOnCheckedChangeListener(null)
                item.cbGroup.isChecked = SoundRuleStore.isGroupEnabled(model.group)
                item.cbGroup.setOnCheckedChangeListener { _, checked ->
                    SoundRuleStore.setGroupEnabled(model.group.id, checked)
                    SoundRuleEngine.invalidate()
                }
                item.llGroup.setOnClickListener {
                    if (!collapsed.remove(model.group.id)) collapsed.add(model.group.id)
                    refresh()
                }
                item.tvGroupMore.setOnClickListener { showGroupMenu(model) }
            }

            private fun bindRule(rule: SoundRule) {
                item.llRule.visibility = View.VISIBLE
                item.tvRuleName.text = rule.name
                item.tvRuleName.setTextColor(primaryTextColor)
                item.tvRulePattern.text = if (rule.isRegex) rule.pattern else "[文本] " + rule.pattern
                item.tvRulePattern.setTextColor(secondaryTextColor)
                item.cbRule.setOnCheckedChangeListener(null)
                item.cbRule.isChecked = rule.id in selected
                item.cbRule.setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(rule.id) else selected.remove(rule.id)
                    val total = visibleRules().size
                    binding.tvSelected.text =
                        getString(R.string.sound_rule_selected, selected.size, total)
                    binding.cbAll.isChecked = total > 0 && selected.size >= total
                }
                item.swRule.setOnCheckedChangeListener(null)
                item.swRule.isChecked = SoundRuleStore.isRuleEnabled(currentSourceFor(rule), rule)
                item.swRule.setOnCheckedChangeListener { _, checked ->
                    SoundRuleStore.setRuleEnabled(rule.id, checked)
                    SoundRuleEngine.invalidate()
                }
                item.tvPreview.setOnClickListener { previewEffect(rule) }
                item.tvEdit.setOnClickListener { editRule(rule) }
                item.tvRuleMore.setOnClickListener { showRuleMenu(rule) }
                item.llRule.setOnClickListener { editRule(rule) }
            }

            private fun bindAi(model: RuleItem.AiRow) {
                item.llAi.visibility = View.VISIBLE
                item.tvAiName.text = model.path + "(" + model.count + ")"
                item.tvAiName.setTextColor(primaryTextColor)
                item.cbAi.setOnCheckedChangeListener(null)
                item.cbAi.isChecked = SoundRuleStore.isAiCategoryEnabled(model.path)
                item.cbAi.setOnCheckedChangeListener { _, checked ->
                    SoundRuleStore.setAiCategoryEnabled(model.path, checked)
                }
            }
        }
    }

    private fun currentSourceFor(rule: SoundRule): SoundRuleSource {
        val direct = tabs[tabIndex].second
        if (direct != null && direct != SoundRuleSource.AI) return direct
        return if (SoundRuleStore.groups(SoundRuleSource.LINK)
                .any { group -> group.id == rule.groupId }
        ) SoundRuleSource.LINK else SoundRuleSource.BASIC
    }

    /**
     * 试听这条规则会发出什么声音。
     *
     * 不能拿规则名去找文件：衔接类规则叫「🎯📖① 章节转场(衔接标题)」，
     * 真正的音效名藏在替换式里的 `(衔接标题音效)` 标记，或者要跑一遍规则才出现。
     * 依次尝试：替换式里的标记 → 用示例文本跑一遍规则取第一个 cue → 最后才退回规则名。
     */
    private fun previewEffect(rule: SoundRule) {
        releasePreview()
        lifecycleScope.launch(Dispatchers.IO) {
            val markerName = Regex("\\(([^()（）\\r\\n]{1,24}?)音效\\)")
                .find(rule.replacement)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
            var file = markerName?.let { SoundPackManager.findByName(it) }
            var resolvedName = markerName
            if (file == null) {
                val sample = rule.sampleText?.takeIf { it.isNotBlank() }
                    ?: rule.name
                val cueName = runCatching {
                    SoundRuleEngine.apply(sample, listOf(rule))
                }.getOrNull()?.cues?.firstOrNull()?.effectName
                if (!cueName.isNullOrBlank()) {
                    resolvedName = cueName
                    file = SoundPackManager.findByName(cueName)
                }
            }
            if (file == null) {
                file = SoundPackManager.findByName(rule.name)
                if (file != null) resolvedName = rule.name
            }
            val target = file
            val name = resolvedName
            withContext(Dispatchers.Main) {
                if (target == null) {
                    toastOnUi(getString(R.string.sound_rule_preview_none, rule.name))
                    return@withContext
                }
                runCatching {
                    previewPlayer = MediaPlayer().apply {
                        setDataSource(target.absolutePath)
                        prepare()
                        start()
                        setOnCompletionListener { releasePreview() }
                    }
                    toastOnUi(getString(R.string.sound_rule_preview_playing, name ?: "", target.name))
                }.onFailure {
                    toastOnUi(getString(R.string.sound_rule_preview_failed, it.localizedMessage ?: ""))
                }
            }
        }
    }

    private fun releasePreview() {
        runCatching {
            previewPlayer?.let { player ->
                if (player.isPlaying) player.stop()
                player.release()
            }
        }
        previewPlayer = null
    }

    private fun showRuleMenu(rule: SoundRule) {
        val options = arrayOf(
            getString(R.string.sound_rule_edit),
            getString(R.string.sound_rule_duplicate),
            getString(R.string.sound_rule_preview),
            getString(R.string.sound_rule_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(rule.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> editRule(rule)
                    1 -> {
                        SoundRuleStore.saveCustomRule(
                            rule.copy(id = 0L, name = rule.name + "（副本）")
                        )
                        SoundRuleEngine.invalidate()
                        refresh()
                    }
                    2 -> previewEffect(rule)
                    else -> {
                        SoundRuleStore.deleteRule(rule.id)
                        SoundRuleEngine.invalidate()
                        refresh()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showGroupMenu(model: RuleItem.GroupRow) {
        val options = arrayOf(
            getString(R.string.sound_rule_group_enable_all),
            getString(R.string.sound_rule_group_disable_all),
            getString(R.string.sound_rule_group_delete_all)
        )
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.sound_rule_group_menu, model.group.displayName))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        SoundRuleStore.setGroupEnabled(model.group.id, true)
                        model.group.rules.forEach { SoundRuleStore.setRuleEnabled(it.id, true) }
                    }
                    1 -> {
                        SoundRuleStore.setGroupEnabled(model.group.id, false)
                        model.group.rules.forEach { SoundRuleStore.setRuleEnabled(it.id, false) }
                    }
                    else -> {
                        model.group.rules.forEach { SoundRuleStore.deleteRule(it.id) }
                    }
                }
                SoundRuleEngine.invalidate()
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 新增或编辑规则。自定义规则直接改自身；内置规则改动写进覆盖表，不改内置正文。
     */
    private fun editRule(source: SoundRule?) {
        val padding = 16.dpToPx()
        val nameInput = EditText(this).apply {
            setText(source?.name.orEmpty())
            hint = getString(R.string.sound_rule_field_name)
            setSingleLine(true)
            setTextColor(primaryTextColor)
        }
        val patternInput = EditText(this).apply {
            setText(source?.pattern.orEmpty())
            hint = getString(R.string.sound_rule_field_pattern)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            setTextColor(primaryTextColor)
        }
        val replacementInput = EditText(this).apply {
            setText(source?.replacement.orEmpty())
            hint = getString(R.string.sound_rule_field_replacement)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            setTextColor(primaryTextColor)
        }
        val regexCheck = CheckBox(this).apply {
            text = getString(R.string.sound_rule_field_regex)
            isChecked = source?.isRegex ?: true
        }
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(nameInput)
            addView(patternInput, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8.dpToPx() })
            addView(replacementInput, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8.dpToPx() })
            addView(regexCheck)
        }
        AlertDialog.Builder(this)
            .setTitle(
                if (source == null) R.string.sound_rule_new else R.string.sound_rule_edit
            )
            .setView(androidx.core.widget.NestedScrollView(this).apply { addView(wrapper) })
            .setPositiveButton(R.string.ok) { _, _ ->
                val pattern = patternInput.text?.toString().orEmpty()
                if (pattern.isBlank()) {
                    toastOnUi(R.string.sound_rule_pattern_required)
                    return@setPositiveButton
                }
                val edited = SoundRule(
                    id = source?.id ?: 0L,
                    groupId = source?.groupId ?: SoundRuleStore.CUSTOM_GROUP_ID,
                    name = nameInput.text?.toString()?.trim().orEmpty()
                        .ifBlank { getString(R.string.sound_rule_new) },
                    enabled = source?.enabled ?: true,
                    isRegex = regexCheck.isChecked,
                    pattern = pattern,
                    replacement = replacementInput.text?.toString().orEmpty(),
                    order = source?.order ?: 0,
                    sampleText = source?.sampleText
                )
                if (source == null || SoundRuleStore.isCustom(source)) {
                    SoundRuleStore.saveCustomRule(edited)
                } else {
                    SoundRuleStore.overrideRule(edited)
                }
                SoundRuleEngine.invalidate()
                refresh()
                toastOnUi(R.string.sound_rule_saved)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}

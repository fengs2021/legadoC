package io.legado.app.ui.book.read.config

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.databinding.ActivitySoundRuleManageBinding
import io.legado.app.databinding.ItemSoundRuleBinding
import io.legado.app.help.sound.SoundRule
import io.legado.app.help.sound.SoundRuleEngine
import io.legado.app.help.sound.SoundRuleGroup
import io.legado.app.help.sound.SoundRuleSource
import io.legado.app.help.sound.SoundRuleStore
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.lib.theme.secondaryTextColor
import io.legado.app.utils.dpToPx
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding

/**
 * 音效规则管理：与 Z 阅读同构的一页。
 *
 * 四个分类（全部 / 普通 / 衔接 / AI）分别对应不同的规则来源；
 * 每个分组可整体启停，单条规则也能单独开关，改的是 user 目录下的状态文件，
 * 规则正文始终来自内置 assets，不占用户空间。
 */
class SoundRuleManageActivity : BaseActivity<ActivitySoundRuleManageBinding>() {

    override val binding by viewBinding(ActivitySoundRuleManageBinding::inflate)

    private var tabIndex = 0
    private var keyword = ""
    private var adapter: RuleAdapter? = null
    private val collapsed = HashSet<Long>()
    private val selected = HashSet<Long>()

    private val tabs = listOf(
        R.string.sound_rule_tab_all to null,
        R.string.sound_rule_tab_basic to SoundRuleSource.BASIC,
        R.string.sound_rule_tab_link to SoundRuleSource.LINK,
        R.string.sound_rule_tab_ai to SoundRuleSource.AI
    )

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
        buildTabs()
        binding.rvRules.layoutManager = LinearLayoutManager(this)
        adapter = RuleAdapter().also { binding.rvRules.adapter = it }
        binding.cbAll.setOnClickListener {
            val all = visibleRules()
            if (selected.size >= all.size && all.isNotEmpty()) selected.clear()
            else {
                selected.clear()
                all.forEach { selected.add(it.id) }
            }
            refresh()
        }
        binding.btnInvert.setOnClickListener {
            val all = visibleRules()
            all.forEach { rule ->
                if (!selected.remove(rule.id)) selected.add(rule.id)
            }
            refresh()
        }
        binding.btnDelete.setOnClickListener {
            if (selected.isEmpty()) {
                toastOnUi(R.string.sound_rule_none_selected)
                return@setOnClickListener
            }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.sound_rule_delete)
                .setMessage(getString(R.string.sound_rule_delete_confirm, selected.size))
                .setPositiveButton(R.string.ok) { _, _ ->
                    SoundRuleStore.deleteRules(selected.toList())
                    selected.clear()
                    refresh()
                    toastOnUi(R.string.sound_rule_deleted)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        refresh()
    }

    private fun buildTabs() {
        binding.llTabs.removeAllViews()
        tabs.forEachIndexed { index, (textRes, _) ->
            val chip = TextView(this).apply {
                text = getString(textRes)
                textSize = 13f
                setPadding(14.dpToPx(), 7.dpToPx(), 14.dpToPx(), 7.dpToPx())
                setTextColor(if (index == tabIndex) accentColor else primaryTextColor)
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

    /** 当前 tab 下可见且可勾选的规则（AI tab 无规则行）。 */
    private fun visibleRules(): List<SoundRule> {
        val source = tabs[tabIndex].second ?: return buildList {
            addAll(SoundRuleStore.groups(SoundRuleSource.LINK).flatMap { it.rules });
            addAll(SoundRuleStore.groups(SoundRuleSource.BASIC).flatMap { it.rules })
        }.filter { matches(it) }
        if (source == SoundRuleSource.AI) return emptyList()
        return SoundRuleStore.groups(source).flatMap { it.rules }.filter { matches(it) }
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
        binding.rvRules.scrollToPosition(0)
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
            val binding = ItemSoundRuleBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            return Holder(binding)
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
                item.cbRule.isChecked = SoundRuleStore.isRuleEnabled(
                    currentSourceFor(rule), rule
                )
                item.cbRule.setOnCheckedChangeListener { _, checked ->
                    SoundRuleStore.setRuleEnabled(rule.id, checked)
                    SoundRuleEngine.invalidate()
                }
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

    private fun showGroupMenu(model: RuleItem.GroupRow) {
        val options = arrayOf(
            getString(R.string.sound_rule_group_enable_all),
            getString(R.string.sound_rule_group_disable_all),
            getString(R.string.sound_rule_group_delete_all)
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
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
                        SoundRuleStore.deleteRules(model.group.rules.map { it.id })
                    }
                }
                SoundRuleEngine.invalidate()
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}

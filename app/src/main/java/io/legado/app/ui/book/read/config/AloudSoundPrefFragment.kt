package io.legado.app.ui.book.read.config

import android.media.MediaPlayer
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import io.legado.app.R
import io.legado.app.help.config.AppConfig
import io.legado.app.help.sound.AloudSoundPaths
import io.legado.app.help.sound.BgmLibrary
import io.legado.app.help.sound.SoundPackManager
import io.legado.app.lib.dialogs.showIntegerInputDialog
import io.legado.app.lib.prefs.fragment.PreferenceFragment
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.putPrefInt
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.launch

/**
 * 「音效与背景音乐」独立设置页的内容。
 *
 * 从朗读设置里拆出来，作为「我的 → 背景音乐与音效」的二级页面，
 * 与音效规则管理并列；包含目录选择、试听、音效包下载、AI 提示词、思考模式、
 * AI 匹配开关、音量与分析字数。
 */
class AloudSoundPrefFragment : PreferenceFragment() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.pref_config_aloud_sound)
        initSoundPackEntry()
        initSoundPromptEntry()
        initSoundValueEntries()
        initRuleModeEntry()
        initSoundDirEntry()
        initSoundPreviewEntries()
        initBgmDirEntry()
    }

        /** 下载音效和音乐：整包下载音效库与配乐库，之后由 AI 在朗读时匹配。 */
        private fun initSoundPackEntry() {
            val preference = findPreference<Preference>("aloudSoundPackDownload") ?: return
            // 状态统计要遍历上万个文件，不能放在主线程（否则点击表现为「没反应」）
            preference.summary = getString(R.string.aloud_pack_download_summary)
            preference.setOnPreferenceClickListener {
                val activity = activity as? androidx.fragment.app.FragmentActivity
                if (activity != null) {
                    SoundPackDialog.show(activity)
                } else {
                    context?.toastOnUi(R.string.aloud_pack_dialog_failed)
                }
                true
            }
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val states = runCatching { SoundPackManager.states() }.getOrDefault(emptyList())
                val downloaded = states.sumOf { it.downloaded }
                val total = states.sumOf { it.total }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    preference.summary = getString(R.string.aloud_pack_download_summary) +
                        "（本地已有 " + downloaded + " / " + total + "）"
                }
            }
        }

        /**
         * 音效音乐目录：点击调用系统文件夹选择器（SAF），选定后持久化授权并立即迁移旧文件。
         * summary 里同时给出真实路径与可写状态，避免"看起来设了其实写不进去"。
         */
        private fun initSoundDirEntry() {
            val preference = findPreference<Preference>("aloudSoundDirPicker") ?: return
            refreshDirSummary(preference)
            preference.setOnPreferenceClickListener {
                soundDirSelect.launch {
                    mode = HandleFileContract.DIR_SYS
                    title = getString(R.string.aloud_pack_dir)
                }
                true
            }
        }

        /**
         * 试听：直接从已下载素材里随机放一首/一个，用来判定「音频输出通道是否正常」。
         * 如果试听能听到声音，说明通道没问题，问题只可能出在音量或触发时机上。
         */
        /** 音乐文件夹：与音效目录分开选，扫描其中的音频作为配乐库。 */
        private fun initBgmDirEntry() {
            val preference = findPreference<Preference>("aloudBgmDirPicker") ?: return
            refreshBgmSummary(preference)
            preference.setOnPreferenceClickListener {
                bgmDirSelect.launch {
                    mode = HandleFileContract.DIR_SYS
                    title = getString(R.string.aloud_bgm_dir)
                }
                true
            }
        }

        private val bgmDirSelect = registerForActivityResult(HandleFileContract()) { result ->
            val uri = result.uri ?: return@registerForActivityResult
            runCatching {
                requireContext().contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            AppConfig.aloudBgmTreeUri = uri.toString()
            AppConfig.aloudBgmDirPath = AloudSoundPaths.bgmTreePath()?.absolutePath.orEmpty()
            AloudSoundPaths.invalidateBgm()
            BgmLibrary.refresh()
            findPreference<Preference>("aloudBgmDirPicker")?.let { refreshBgmSummary(it) }
            toastOnUi(
                getString(
                    R.string.aloud_bgm_dir_switched,
                    AppConfig.aloudBgmDirPath.ifBlank { uri.toString() }
                )
            )
        }

        private fun refreshBgmSummary(preference: Preference) {
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val root = AloudSoundPaths.bgmRoot()
                val count = runCatching { BgmLibrary.entries().size }.getOrDefault(0)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    preference.summary = getString(
                        if (count > 0) R.string.aloud_bgm_dir_summary
                        else R.string.aloud_bgm_dir_empty,
                        root.absolutePath,
                        count
                    )
                }
            }
        }
        private fun initSoundPreviewEntries() {
            val bgm = findPreference<Preference>("aloudSoundPreviewBgm")
            bgm?.setOnPreferenceClickListener {
                previewBgmFromLibrary()
                true
            }
            val effect = findPreference<Preference>("aloudSoundPreviewEffect")
            effect?.setOnPreferenceClickListener {
                previewPackAudio(packId = "fx_drama", label = getString(R.string.aloud_preview_effect))
                true
            }
        }

        /** 试听音乐目录里随机一首。 */
        private fun previewBgmFromLibrary() {
            releasePreviewPlayer()
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val file = BgmLibrary.entries().randomOrNull()?.file
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (file == null) {
                        toastOnUi(getString(R.string.aloud_preview_no_files, getString(R.string.aloud_preview_bgm)))
                        return@withContext
                    }
                    runCatching {
                        previewPlayer = MediaPlayer().apply {
                            setDataSource(file.absolutePath)
                            prepare()
                            start()
                            setOnCompletionListener { releasePreviewPlayer() }
                        }
                        toastOnUi(getString(R.string.aloud_preview_playing, file.name))
                    }.onFailure {
                        toastOnUi(getString(R.string.aloud_preview_failed, it.localizedMessage ?: ""))
                    }
                }
            }
        }

        private fun previewPackAudio(packId: String, label: String) {
            releasePreviewPlayer()
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val pack = SoundPackManager.pack(packId)
                val file = pack?.files?.asSequence()
                    ?.map { SoundPackManager.localFile(pack, it) }
                    ?.filter { it.isFile && it.length() > 0 }
                    ?.shuffled()
                    ?.firstOrNull()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (file == null) {
                        toastOnUi(getString(R.string.aloud_preview_no_files, label))
                        return@withContext
                    }
                    runCatching {
                        previewPlayer = android.media.MediaPlayer().apply {
                            setAudioAttributes(
                                android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build()
                            )
                            setDataSource(file.absolutePath)
                            prepare()
                            start()
                            setOnCompletionListener { releasePreviewPlayer() }
                        }
                        toastOnUi(getString(R.string.aloud_preview_playing, file.name))
                    }.onFailure {
                        toastOnUi(getString(R.string.aloud_preview_failed, it.localizedMessage ?: ""))
                    }
                }
            }
        }

        private fun releasePreviewPlayer() {
            runCatching {
                previewPlayer?.let { player ->
                    if (player.isPlaying) player.stop()
                    player.release()
                }
            }
            previewPlayer = null
        }

        /** 试听用的播放器，只在这个设置页里活 */
        private var previewPlayer: MediaPlayer? = null

        override fun onDestroy() {
            releasePreviewPlayer()
            super.onDestroy()
        }

        private val soundDirSelect = registerForActivityResult(HandleFileContract()) { result ->
            val uri = result.uri ?: return@registerForActivityResult
            runCatching {
                requireContext().contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            AppConfig.aloudSoundTreeUri = uri.toString()
            AloudSoundPaths.invalidate()
            val preference = findPreference<Preference>("aloudSoundDirPicker")
            // 先立刻反映用户的选择：迁移上万文件要几分钟，不能等它跑完才刷新
            val picked = AloudSoundPaths.treePath()
            if (picked != null && preference != null) {
                preference.summary = getString(
                    R.string.aloud_pack_dir_summary_migrating,
                    picked.absolutePath
                )
                toastOnUi(getString(R.string.aloud_pack_dir_switched, picked.absolutePath))
            } else {
                toastOnUi(getString(R.string.aloud_pack_dir_unresolved, uri.toString()))
            }
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { AloudSoundPaths.migrateFromPrivate() }
                val status = AloudSoundPaths.status()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    preference?.let { refreshDirSummary(it, status) }
                    if (!status.writable) {
                        toastOnUi(R.string.aloud_pack_dir_not_writable)
                    }
                }
            }
        }

        private fun refreshDirSummary(preference: Preference) {
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val status = AloudSoundPaths.status()
                val count = runCatching {
                    SoundPackManager.packs().sumOf { pack ->
                        pack.files.count { rel ->
                            val f = SoundPackManager.localFile(pack, rel)
                            f.isFile && f.length() > 0
                        }
                    }
                }.getOrDefault(0)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    preference.summary = getString(
                        R.string.aloud_sound_dir_summary,
                        status.path,
                        count
                    )
                }
            }
        }

        private fun refreshDirSummary(
            preference: Preference,
            status: AloudSoundPaths.Status
        ) {
            preference.summary = getString(
                if (status.writable) R.string.aloud_pack_dir_summary
                else R.string.aloud_pack_dir_summary_unwritable,
                status.path
            )
        }

        /** 音量与分析字数是数值项：点击直接弹输入框，避免只有滑块、看不出点没点上。 */
        /** 音效替换档位：下拉选择关闭 / 普通音效 / 全部音效，摘要显示当前档位。 */
        private fun initRuleModeEntry() {
            val preference = findPreference<androidx.preference.ListPreference>("aloudSoundRuleMode")
                ?: return
            preference.summary = io.legado.app.help.sound.SoundRuleMode.of(preference.value).title
            preference.setOnPreferenceChangeListener { pref, newValue ->
                pref.summary = io.legado.app.help.sound.SoundRuleMode.of(newValue as? String).title
                true
            }
        }

        private fun initSoundValueEntries() {
            bindIntPreference("aloudSoundEffectVolume", R.string.aloud_sound_effect_volume, 0..100, 100)
            bindIntPreference(
                "aloudSoundCueOffsetChars",
                R.string.aloud_sound_cue_offset,
                -200..200,
                0
            )
            bindIntPreference("aloudBgmVolume", R.string.aloud_bgm_volume, 0..100, 30)
            bindIntPreference(
                "aloudSoundAnalysisChars",
                R.string.aloud_pack_analysis_chars,
                120..2000,
                480
            )
        }

        private fun bindIntPreference(key: String, titleRes: Int, range: IntRange, default: Int) {
            val preference = findPreference<Preference>(key) ?: return
            preference.setOnPreferenceClickListener {
                val value = getPrefInt(key, default).coerceIn(range.first, range.last)
                showIntegerInputDialog(
                    title = titleRes,
                    currentValue = value,
                    validRange = range,
                    defaultValue = default
                ) { confirmed ->
                    putPrefInt(key, confirmed)
                    preference.summary = getString(R.string.aloud_value_summary, confirmed)
                }
                true
            }
        }

        /** AI 提示词：三类提示词各自可多条、单选启用。 */
        private fun initSoundPromptEntry() {
            val preference = findPreference<Preference>("aloudSoundPromptEntry") ?: return
            preference.setOnPreferenceClickListener {
                val activity = activity as? androidx.fragment.app.FragmentActivity
                if (activity != null) {
                    SoundPromptDialog.show(activity)
                }
                true
            }
        }

}

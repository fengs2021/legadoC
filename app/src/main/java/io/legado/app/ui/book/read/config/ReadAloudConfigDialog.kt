package io.legado.app.ui.book.read.config

import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.preference.ListPreference
import androidx.preference.Preference
import io.legado.app.R
import io.legado.app.base.BasePrefDialogFragment
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.help.IntentHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.tts.ReadAloudDebugLog
import io.legado.app.lib.dialogs.showDecimalInputDialog
import io.legado.app.lib.dialogs.showIntegerInputDialog
import io.legado.app.lib.permission.Permissions
import io.legado.app.lib.permission.PermissionsCompat
import io.legado.app.help.sound.AloudSoundPaths
import io.legado.app.help.sound.BgmLibrary
import io.legado.app.ui.file.HandleFileContract
import android.media.MediaPlayer
import io.legado.app.help.sound.SoundPackManager
import io.legado.app.lib.prefs.SwitchPreference
import io.legado.app.lib.prefs.fragment.PreferenceFragment
import io.legado.app.lib.theme.primaryColor
import io.legado.app.model.ReadAloud
import io.legado.app.service.BaseReadAloudService
import io.legado.app.utils.StringUtils
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.putPrefInt
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.postEvent
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.setLayout
import io.legado.app.utils.showDialogFragment
import java.math.BigDecimal
import kotlin.math.roundToInt

class ReadAloudConfigDialog : BasePrefDialogFragment() {
    private val readAloudPreferTag = "readAloudPreferTag"

    override fun onStart() {
        super.onStart()
        dialog?.window?.run {
            setBackgroundDrawableResource(R.color.transparent)
            setLayout(0.9f, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = LinearLayout(requireContext())
        view.id = R.id.tag1
        container?.addView(view)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        var preferenceFragment = childFragmentManager.findFragmentByTag(readAloudPreferTag)
        if (preferenceFragment == null) preferenceFragment = ReadAloudPreferenceFragment()
        childFragmentManager.beginTransaction()
            .replace(view.id, preferenceFragment, readAloudPreferTag)
            .commit()
    }

    class ReadAloudPreferenceFragment : PreferenceFragment(),
        SpeakEngineDialog.CallBack,
        SharedPreferences.OnSharedPreferenceChangeListener {

        private val speakEngineSummary: String
            get() {
                val ttsEngine = ReadAloud.ttsEngine
                    ?: return getString(R.string.system_tts)
                if (ttsEngine == ReadAloud.SOURCE_AUDIO_ENGINE_ID) {
                    return getString(R.string.source_audio_engine)
                }
                if (StringUtils.isNumeric(ttsEngine)) {
                    return appDb.httpTTSDao.getName(ttsEngine.toLong())
                        ?: getString(R.string.http_tts_missing, ttsEngine)
                }
                return ReadAloud.selectedEngineLabel() ?: getString(R.string.system_tts)
            }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            addPreferencesFromResource(R.xml.pref_config_aloud)
            initReadAloudLogEntry()
            initSoundPackEntry()
            initSoundPromptEntry()
            initSoundValueEntries()
            initSoundDirEntry()
            initSoundPreviewEntries()
            initBgmDirEntry()
            upSpeakEngineSummary()
            initPhoneCallPausePreference()
            initFloatOnDesktopPreference()
            upFloatOnDesktopPreference()
            upCoverRotationDurationSummary()
            upScrollFollowTimeoutSummary()
            upProgressPollIntervalSummary()
            upBluetoothReadAloudSkipIntervalSummary()
            upPlaybackPanelDurationSummary()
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
        private fun initSoundValueEntries() {
            bindIntPreference("aloudSoundEffectVolume", R.string.aloud_sound_effect_volume, 0..100, 80)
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

        /** 朗读日志：查看/复制最近合成与播放过程，排查引擎失败的原因。 */
        private fun initReadAloudLogEntry() {
            val preference = findPreference<Preference>("read_aloud_log") ?: return
            preference.summary = getString(R.string.read_aloud_log_summary) +
                "（当前 ${ReadAloudDebugLog.size()} 条）"
            preference.setOnPreferenceClickListener {
                showReadAloudLog()
                true
            }
        }

        private fun showReadAloudLog() {
            val context = requireContext()
            val textView = android.widget.TextView(context).apply {
                text = ReadAloudDebugLog.dump()
                setTextIsSelectable(true)
                textSize = 10f
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(24, 24, 24, 24)
            }
            val scroll = android.widget.ScrollView(context).apply { addView(textView) }
            androidx.appcompat.app.AlertDialog.Builder(context)
                .setTitle("朗读日志")
                .setView(scroll)
                .setPositiveButton("复制全部") { _, _ ->
                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    clipboard.setPrimaryClip(
                        android.content.ClipData.newPlainText("readAloudLog", ReadAloudDebugLog.dump())
                    )
                }
                .setNeutralButton("清空") { _, _ ->
                    ReadAloudDebugLog.clear()
                }
                .setNegativeButton("关闭", null)
                .show()
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            listView.background = null
            listView.clipToPadding = true
            listView.setEdgeEffectColor(primaryColor)
        }

        override fun onResume() {
            super.onResume()
            preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
        }

        override fun onPause() {
            preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
            super.onPause()
        }

        override fun onPreferenceTreeClick(preference: Preference): Boolean {
            when (preference.key) {
                PreferKey.ttsEngine -> showDialogFragment(SpeakEngineDialog())
                "sysTtsConfig" -> IntentHelp.openTTSSetting()
                "ttsCacheSettings" -> showDialogFragment(TtsCacheConfigDialog())
                PreferKey.readAloudCoverRotationDuration -> showCoverRotationDurationDialog()
                PreferKey.readAloudScrollFollowTimeout -> showScrollFollowTimeoutDialog()
                PreferKey.readAloudProgressPollInterval -> showProgressPollIntervalDialog()
                PreferKey.bluetoothReadAloudSkipInterval ->
                    showBluetoothReadAloudSkipIntervalDialog()
                PreferKey.readAloudPlaybackPanelDuration -> showPlaybackPanelDurationDialog()
            }
            return super.onPreferenceTreeClick(preference)
        }

        private fun showScrollFollowTimeoutDialog() {
            showIntegerInputDialog(
                title = R.string.read_aloud_scroll_follow_timeout_dialog_title,
                currentValue = AppConfig.readAloudScrollFollowTimeout,
                validRange = 0..10000,
                defaultValue = 3000
            ) {
                AppConfig.readAloudScrollFollowTimeout = it
                upScrollFollowTimeoutSummary()
            }
        }

        private fun upScrollFollowTimeoutSummary() {
            findPreference<Preference>(PreferKey.readAloudScrollFollowTimeout)?.summary =
                getString(
                    R.string.read_aloud_scroll_follow_timeout_value,
                    AppConfig.readAloudScrollFollowTimeout
                )
        }

        private fun showProgressPollIntervalDialog() {
            showIntegerInputDialog(
                title = R.string.read_aloud_progress_poll_interval_dialog_title,
                currentValue = AppConfig.readAloudProgressPollInterval,
                validRange = 100..5000,
                defaultValue = 500
            ) {
                AppConfig.readAloudProgressPollInterval = it
                upProgressPollIntervalSummary()
            }
        }

        private fun upProgressPollIntervalSummary() {
            findPreference<Preference>(PreferKey.readAloudProgressPollInterval)?.summary =
                getString(
                    R.string.read_aloud_progress_poll_interval_value,
                    AppConfig.readAloudProgressPollInterval
                )
        }

        private fun showBluetoothReadAloudSkipIntervalDialog() {
            showIntegerInputDialog(
                title = R.string.bluetooth_read_aloud_skip_interval_dialog_title,
                currentValue = AppConfig.bluetoothReadAloudSkipInterval,
                validRange = 0..Int.MAX_VALUE,
                defaultValue = AppConfig.DEFAULT_BLUETOOTH_READ_ALOUD_SKIP_INTERVAL
            ) {
                AppConfig.bluetoothReadAloudSkipInterval = it
                upBluetoothReadAloudSkipIntervalSummary()
            }
        }

        private fun upBluetoothReadAloudSkipIntervalSummary() {
            findPreference<Preference>(PreferKey.bluetoothReadAloudSkipInterval)?.summary =
                getString(
                    R.string.bluetooth_read_aloud_skip_interval_value,
                    AppConfig.bluetoothReadAloudSkipInterval
                )
        }

        private fun showPlaybackPanelDurationDialog() {
            showIntegerInputDialog(
                title = R.string.read_aloud_playback_panel_duration_dialog_title,
                currentValue = AppConfig.readAloudPlaybackPanelDuration,
                validRange =
                    AppConfig.MIN_READ_ALOUD_PLAYBACK_PANEL_DURATION..
                            AppConfig.MAX_READ_ALOUD_PLAYBACK_PANEL_DURATION,
                defaultValue = AppConfig.DEFAULT_READ_ALOUD_PLAYBACK_PANEL_DURATION
            ) {
                AppConfig.readAloudPlaybackPanelDuration = it
                upPlaybackPanelDurationSummary()
            }
        }

        private fun upPlaybackPanelDurationSummary() {
            findPreference<Preference>(PreferKey.readAloudPlaybackPanelDuration)?.summary =
                getString(
                    R.string.read_aloud_playback_panel_duration_summary,
                    AppConfig.readAloudPlaybackPanelDuration
                )
        }

        private fun showCoverRotationDurationDialog() {
            val secondsRange =
                (AppConfig.MIN_READ_ALOUD_COVER_ROTATION_DURATION / 1000.0)..
                        (AppConfig.MAX_READ_ALOUD_COVER_ROTATION_DURATION / 1000.0)
            showDecimalInputDialog(
                title = R.string.read_aloud_cover_rotation_duration_dialog_title,
                currentValue = AppConfig.readAloudCoverRotationDuration / 1000.0,
                validRange = secondsRange,
                defaultValue = AppConfig.DEFAULT_READ_ALOUD_COVER_ROTATION_DURATION / 1000.0
            ) {
                AppConfig.readAloudCoverRotationDuration = (it * 1000).roundToInt()
                upCoverRotationDurationSummary()
            }
        }

        private fun upCoverRotationDurationSummary() {
            val seconds = BigDecimal.valueOf(
                AppConfig.readAloudCoverRotationDuration / 1000.0
            ).stripTrailingZeros().toPlainString()
            findPreference<Preference>(PreferKey.readAloudCoverRotationDuration)?.summary =
                getString(R.string.read_aloud_cover_rotation_duration_summary, seconds)
        }

        override fun onSharedPreferenceChanged(
            sharedPreferences: SharedPreferences?,
            key: String?
        ) {
            when (key) {
                PreferKey.pageSplit, PreferKey.streamReadAloudAudio, PreferKey.ttsWavMode,
                PreferKey.ttsRealtimeCache -> {
                    if (BaseReadAloudService.isRun) {
                        postEvent(EventBus.MEDIA_BUTTON, false)
                    }
                }

                PreferKey.readAloudFloatOnDesktop -> {
                    postEvent(PreferKey.readAloudFloatOnDesktop, "")
                }

                PreferKey.readAloudHideFloatingWindow -> {
                    upFloatOnDesktopPreference()
                    postEvent(PreferKey.readAloudHideFloatingWindow, "")
                }

                PreferKey.readAloudHidePlaybackPanel,
                PreferKey.readAloudHidePagePanel,
                PreferKey.readAloudPanelOnPageFooter -> {
                    postEvent(key, "")
                }

                PreferKey.readAloudScrollFollowTimeout -> upScrollFollowTimeoutSummary()
                PreferKey.readAloudProgressPollInterval -> upProgressPollIntervalSummary()
                PreferKey.bluetoothReadAloudSkipInterval ->
                    upBluetoothReadAloudSkipIntervalSummary()
                PreferKey.readAloudPlaybackPanelDuration -> {
                    upPlaybackPanelDurationSummary()
                    postEvent(key, "")
                }
                PreferKey.readAloudCoverRotationDuration -> upCoverRotationDurationSummary()

                PreferKey.ignoreAudioFocus -> {
                    Unit
                }
            }
        }

        private fun initFloatOnDesktopPreference() {
            findPreference<SwitchPreference>(PreferKey.readAloudFloatOnDesktop)
                ?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as? Boolean ?: return@OnPreferenceChangeListener true
                    if (enabled && !hasOverlayPermission()) {
                        requestOverlayPermission()
                    }
                    true
                }
        }

        private fun upFloatOnDesktopPreference() {
            findPreference<SwitchPreference>(PreferKey.readAloudFloatOnDesktop)?.isEnabled =
                !AppConfig.readAloudHideFloatingWindow
        }

        private fun initPhoneCallPausePreference() {
            findPreference<SwitchPreference>(PreferKey.pauseReadAloudWhilePhoneCalls)
                ?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { preference, newValue ->
                    val enabled = newValue as? Boolean ?: return@OnPreferenceChangeListener true
                    if (!enabled || hasReadPhoneStatePermission()) {
                        return@OnPreferenceChangeListener true
                    }
                    PermissionsCompat.Builder()
                        .addPermissions(Permissions.READ_PHONE_STATE)
                        .rationale(R.string.read_aloud_read_phone_state_permission_rationale)
                        .onGranted {
                            AppConfig.pauseReadAloudWhilePhoneCalls = true
                            (preference as? SwitchPreference)?.isChecked = true
                        }
                        .onDenied {
                            AppConfig.pauseReadAloudWhilePhoneCalls = false
                            (preference as? SwitchPreference)?.isChecked = false
                        }
                        .request()
                    false
                }
        }

        private fun hasReadPhoneStatePermission(): Boolean {
            return ContextCompat.checkSelfPermission(
                requireContext(),
                Permissions.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
        }

        private fun hasOverlayPermission(): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                    Settings.canDrawOverlays(requireContext())
        }

        private fun requestOverlayPermission() {
            PermissionsCompat.Builder()
                .addPermissions(Permissions.SYSTEM_ALERT_WINDOW)
                .rationale(R.string.float_permission_rationale)
                .request()
        }

        private fun upPreferenceSummary(preference: Preference?, value: String) {
            when (preference) {
                is ListPreference -> {
                    val index = preference.findIndexOfValue(value)
                    preference.summary = if (index >= 0) preference.entries[index] else null
                }

                else -> {
                    preference?.summary = value
                }
            }
        }

        override fun upSpeakEngineSummary() {
            upPreferenceSummary(
                findPreference(PreferKey.ttsEngine),
                speakEngineSummary
            )
        }
    }
}

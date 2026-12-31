package io.legado.app.help.sound

import android.content.Context
import io.legado.app.constant.AppLog
import io.legado.app.help.config.AppConfig
import io.legado.app.help.tts.ReadAloudDebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * AI 朗读音效与背景音乐的统一入口。
 *
 * 播放侧三条来源并存，按优先级命中：
 * 1. AI 时间线：哪一段第几个字放哪个音效、本章用哪首配乐；
 * 2. 本地关键词匹配：AI 不可用或还没生成时间线时的兜底，保证开关打开就有声音；
 * 3. 本书手动规则：用户自己加的本地音效与曲目。
 *
 * 每个决策点都写进朗读日志（tag 音效 / 配乐），便于直接定位「为什么没响」。
 */
class AloudSoundEngine(
    private val context: Context,
    private val scope: CoroutineScope
) {

    // BgmPlayer 内部自己把 ExoPlayer 访问收敛到主线程，这里不传 scope
    private val bgm = BgmPlayer(context)
    private val soundEffect = SoundEffectPlayer()
    private val localMatcher = LocalSoundMatcher()

    private var bookUrl: String? = null
    private var attached = false
    private var chapterIndex: Int = -1
    @Volatile
    private var config: BookAloudSoundConfig = BookAloudSoundConfig()

    private var timelineJob: Job? = null
    private var setupJob: Job? = null

    @Volatile
    private var timeline: AiSoundTimelineHelper.Timeline? = null
    private var chapterSegments: List<String> = emptyList()
    private var pendingCues: List<AiSoundTimelineHelper.SoundCue> = emptyList()
    private var currentBgmName: String? = null
    private val firedCueKeys: MutableSet<String> = mutableSetOf()

    /**
     * 挂载：主线程只做状态切换，所有磁盘与索引工作都在后台。
     *
     * 音效素材规模上万，之前挂在主线程做的配置读取、时间线读取、音乐库扫描与本地匹配索引
     * 构建会让「点朗读」明显卡一下；这里拆成两段——先把配置与时间线读出来（两次小文件读），
     * 让起播后立刻有音效可用；再把重活（目录迁移、音效名索引、音乐库扫描、本地匹配索引）
     * 放到后面跑，不拖起播。
     */
    fun attach(bookUrl: String?, chapterIndex: Int, segments: List<String> = emptyList()) {
        if (attached) detach()
        this.bookUrl = bookUrl
        this.chapterIndex = chapterIndex
        attached = true
        // 必须带上章节段落：AI 音效编排只认 chapterSegments，为空时 requestTimeline 直接跳过，
        // 表现为「开了 AI 匹配却从不生成时间线」。
        chapterSegments = segments

        setupJob = scope.launch {
            val ruleMode = SoundRuleMode.of(AppConfig.aloudSoundRuleMode)
            // 第一段：轻量读取，尽快让本段就有音效
            val cfg = runCatching { AloudSoundStore.getConfig(bookUrl) }
                .onFailure { AppLog.put("朗读音效配置读取失败", it) }
                .getOrDefault(BookAloudSoundConfig())
            val cachedTimeline = if (bookUrl.isNullOrBlank()) {
                null
            } else {
                runCatching { AiSoundTimelineHelper.loadCached(bookUrl, chapterIndex) }.getOrNull()
            }
            if (!attached) return@launch
            config = cfg
            timeline = cachedTimeline
            log("挂载：书=" + (bookUrl ?: "<空>") + " 章=" + chapterIndex +
                    " 音效替换=" + SoundRuleMode.of(AppConfig.aloudSoundRuleMode).title +
                    " 规则可用=" + (ruleMode != SoundRuleMode.OFF && SoundRuleEngine.isAvailable) +
                    " 配乐开关=" + AppConfig.aloudBgmEnabled +
                    " AI匹配=" + AppConfig.aloudSoundAiMatch +
                    " 手动规则=" + cfg.effectRules.size +
                    " 手动曲目=" + cfg.bgmTracks.size)
            soundEffect.configure(
                rules = if (ruleMode != SoundRuleMode.OFF) cfg.effectRules else emptyList(),
                volume = kotlin.math.sqrt(AppConfig.aloudSoundEffectVolume.coerceIn(0, 100) / 100f)
            )
            bgm.setTracks(
                newTracks = if (AppConfig.aloudBgmEnabled) cfg.bgmTracks else emptyList(),
                volume = AppConfig.aloudBgmVolume / 100f,
            )
            log(
                if (cachedTimeline == null) "本章无时间线缓存"
                else "时间线缓存命中：cue " + cachedTimeline.cues.size + " 条，配乐=" + cachedTimeline.bgmName
            )

            // 第二段：重活。索引类工作都有幂等缓存，只有内容变化后才会真正重建。
            // 首次挂载要建上万个文件的索引，先让起播与首段合成稳定下来再动手，
            // 避免用户刚点朗读就看到掉帧。
            kotlinx.coroutines.delay(1500)
            if (!attached) return@launch
            runCatching { AloudSoundPaths.migrateFromPrivate() }
                .onFailure { AppLog.put("音效目录迁移失败", it) }
            // 只读磁盘清单建索引（毫秒级）；清单缺失说明还没扫过，交给后台重建。
            if (SoundFileCache.snapshot() == null) {
                log("音效文件清单缺失，本次不建索引，已转后台重建")
                SoundPackManager.rebuildFileCache()
            } else {
                runCatching { SoundPackManager.warmUpIndex() }
                    .onFailure { AppLog.put("音效名索引构建失败", it) }
            }
            // 规则正则与预筛关键字在后台预热，避免首次朗读时集中编译（实测首次 700ms）
            runCatching { SoundRuleEngine.warmUpRules() }
                .onFailure { AppLog.put("音效规则预热失败", it) }
            if (!attached) return@launch
            applyTimeline()
            ensureBgmPlayable(chapterIndex)
            runCatching { BgmLibrary.entries() }
                .onFailure { AppLog.put("音乐库扫描失败", it) }
            if (ruleMode != SoundRuleMode.OFF) {
                runCatching { localMatcher.build() }
                    .onFailure { AppLog.put("本地音效索引构建失败", it) }
            }
        }
    }

    fun onChapterChanged(chapterIndex: Int, segments: List<String> = emptyList()) {
        if (!attached) return
        val changed = chapterIndex != this.chapterIndex
        if (segments.isNotEmpty()) chapterSegments = segments
        // 朗读每个段落都会调用本方法：同一章内不重做任何播放动作，
        // 否则配乐会跟着每一段从头开始。
        if (!changed) {
            // 章节没变但此前没有段落（挂载时未传），这里补一次 AI 编排
            if (chapterSegments.isNotEmpty() && timeline == null) requestTimeline()
            return
        }
        this.chapterIndex = chapterIndex
        val url = bookUrl
        timeline = if (url.isNullOrBlank()) null else AiSoundTimelineHelper.loadCached(url, chapterIndex)
        applyTimeline()
        ensureBgmPlayable(chapterIndex)
        if (timeline == null) requestTimeline()
    }

    private fun requestTimeline() {
        val url = bookUrl ?: return
        if (chapterSegments.isEmpty()) {
            log("跳过 AI 匹配：本章段落为空");
            return
        }
        if (!AppConfig.aloudSoundAiMatch) {
            log("跳过 AI 匹配：开关关闭，走本地关键词匹配");
            return
        }
        if (!AiSoundTimelineHelper.isAvailable()) {
            log("跳过 AI 匹配：AI 未配置或音效索引为空，走本地关键词匹配");
            return
        }
        if (timelineJob?.isActive == true) return
        val segments = chapterSegments
        val index = chapterIndex
        log("AI 匹配开始：段落 " + segments.size + " 段，分析字数 " + AppConfig.aloudSoundAnalysisChars);
        timelineJob = scope.launch {
            runCatching {
                AiSoundTimelineHelper.generate(
                    bookUrl = url,
                    chapterIndex = index,
                    segments = segments,
                    bgmNames = downloadedBgmNames(),
                    analysisChars = AppConfig.aloudSoundAnalysisChars
                )
            }.onSuccess { generated ->
                log("AI 匹配完成：cue " + generated.cues.size + " 条，配乐=" + generated.bgmName);
                if (!attached || index != chapterIndex) return@onSuccess
                timeline = generated
                applyTimeline()
                ensureBgmPlayable(chapterIndex)
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                log("AI 匹配失败，改用本地关键词匹配：" + (it.localizedMessage ?: it.javaClass.simpleName));
                AppLog.put("AI 音效匹配失败", it)
            }
        }
    }

    /** 配乐候选来自用户的音乐目录（BgmLibrary），不再依赖下载包。 */
    private fun downloadedBgmNames(): List<String> = BgmLibrary.names()

    private fun downloadedBgmFiles(): List<File> = BgmLibrary.entries().map { it.file }

    private fun applyTimeline() {
        val current = timeline ?: return
        val files = current.cues.mapNotNull { cue -> SoundPackManager.findByName(cue.effectName) }
            .distinctBy { it.absolutePath }
        if (files.isEmpty()) {
            if (current.cues.isNotEmpty()) {
                log("时间线里的音效本地都找不到文件，请确认音效包已下载完成");
            }
        } else {
            soundEffect.preloadFiles(files)
            log("预加载音效 " + files.size + " 个");
        }
    }

    /** 配乐来源优先级：AI 指定 → 本书手动曲目 → 已下载音乐包按章节轮换。 */
    private fun ensureBgmPlayable(chapterIndex: Int) {
        if (!AppConfig.aloudBgmEnabled) {
            log("配乐关闭：跳过");
            return
        }
        val aiTrack = timeline?.bgmName?.takeIf { it.isNotBlank() }
            ?.let { name -> BgmLibrary.findByName(name) ?: SoundPackManager.findByName(name) }
        if (aiTrack != null) {
            bgm.setTracks(
                newTracks = listOf(
                    BgmTrack(
                        id = "ai:" + aiTrack.absolutePath,
                        name = aiTrack.name.substringBeforeLast('.'),
                        filePath = aiTrack.absolutePath,
                        volume = 1f,
                        loop = true
                    )
                ),
                volume = AppConfig.aloudBgmVolume / 100f,
            )
            bgm.startForChapter(chapterIndex)
            log("配乐使用 AI 选曲：" + aiTrack.name);
            return
        }
        if (config.bgmTracks.any { it.isUsable }) {
            bgm.startForChapter(chapterIndex)
            log("配乐使用本书手动曲目 " + config.bgmTracks.size + " 首");
            return
        }
        val packFiles = downloadedBgmFiles()
        if (packFiles.isNotEmpty() && (timeline?.bgmCues?.isNotEmpty() == true)) {
            bgm.setTracks(
                newTracks = packFiles.map { file ->
                    BgmTrack(
                        id = "pack:" + file.absolutePath,
                        name = file.name.substringBeforeLast('.'),
                        filePath = file.absolutePath,
                        volume = 1f,
                        loop = true
                    )
                },
                volume = AppConfig.aloudBgmVolume / 100f,
            )
            val first = timeline?.bgmCues?.firstOrNull()?.name
            if (!first.isNullOrBlank()) {
                currentBgmName = first
                bgm.playTrackByName(first)
            } else {
                bgm.startForChapter(chapterIndex)
            }
            log("配乐使用分段编排：共 " + (timeline?.bgmCues?.size ?: 0) + " 次切换，曲库 " + packFiles.size + " 首")
            return
        }
        if (packFiles.isEmpty()) {
            log("没有可用配乐：音乐包未下载，且本书没有手动曲目");
            return
        }
        bgm.setTracks(
            newTracks = packFiles.map { file ->
                BgmTrack(
                    id = "pack:" + file.absolutePath,
                    name = file.name.substringBeforeLast('.'),
                    filePath = file.absolutePath,
                    volume = 1f,
                    loop = true
                )
            },
            volume = AppConfig.aloudBgmVolume / 100f,
        )
        bgm.startForChapter(chapterIndex)
        log("配乐使用音乐包按章轮换：共 " + packFiles.size + " 首");
    }

    /**
     * 一段开始播放。
     *
     * [ruleCues] 是音效替换规则从正文里抽出来的标记位置：有它就优先用规则音效
     * （Z 阅读的实际做法，位置就是字符偏移），没有才回退到 AI 时间线。
     */
    fun onSegmentStarted(
        segmentIndex: Int,
        text: String?,
        ruleCues: List<SoundRuleEngine.EffectCue> = emptyList()
    ) {
        if (!attached) return
        // 分段配乐：按 LLM 的编排在该段开头切曲，同一首保持不动
        if (AppConfig.aloudBgmEnabled) {
            val target = timeline?.bgmFor(segmentIndex)
            if (!target.isNullOrBlank() && target != currentBgmName) {
                currentBgmName = target
                bgm.playTrackByName(target)
                log("配乐切换：" + target + " @段" + segmentIndex)
            }
        }
        firedCueKeys.clear()
        val fromRules = ruleCues.map { cue ->
            AiSoundTimelineHelper.SoundCue(
                segmentIndex = segmentIndex,
                effectName = cue.effectName,
                offsetChars = cue.offset,
                volume = 1f
            )
        }.sortedBy { it.offsetChars }
        pendingCues = if (fromRules.isNotEmpty()) {
            fromRules
        } else {
            timeline?.cuesFor(segmentIndex).orEmpty()
        }
        if (fromRules.isNotEmpty()) {
            val files = fromRules.mapNotNull { SoundPackManager.findByName(it.effectName) }
            if (files.size < fromRules.size) {
                val missing = fromRules.map { it.effectName }
                    .filter { SoundPackManager.findByName(it) == null }
                log("规则音效缺文件：" + missing.joinToString("、"))
            }
            if (files.isNotEmpty()) soundEffect.preloadFiles(files.distinctBy { it.absolutePath })
            log("规则音效就绪：段=" + segmentIndex + " 数量=" + fromRules.size)
        }
        if (SoundRuleMode.of(AppConfig.aloudSoundRuleMode) != SoundRuleMode.OFF) {
            io.legado.app.help.tts.AloudPerfProbe.measure("音效.规则触发") {
                runCatching { soundEffect.onText(text) }
                    .onFailure { AppLog.put("音效触发异常", it) }
            }
            io.legado.app.help.tts.AloudPerfProbe.measure("音效.触发cue") { fireCuesUpTo(0) }
            // 没有可用 cue（AI 未生成、规则只命中缺文件、或本段无规则）时走本地关键词匹配。
            // 以前只要规则有 cue 就彻底跳过本地匹配，缺文件时整段静音，表现为“匹配很少”。
            val hasPlayableCue = pendingCues.any {
                SoundPackManager.findByName(it.effectName)?.isFile == true
            }
            if (!hasPlayableCue) {
                val hit = io.legado.app.help.tts.AloudPerfProbe.measure("音效.本地匹配") {
                    runCatching { localMatcher.match(text.orEmpty()) }.getOrNull()
                }
                if (hit != null) {
                    soundEffect.playFile(hit.first, effectVolume(1f))
                }
            }
        }
    }

    fun onSegmentProgress(charOffset: Int) {
        if (!attached || pendingCues.isEmpty()) return
        fireCuesUpTo(charOffset)
    }

    /**
     * 音效最终音量。
     *
     * SoundPool 的 volume 是线性幅度，0.7 听起来就已经明显偏小；
     * 这里对用户百分比做平方根（感知曲线），并对 cue 自带音量设 0.9 下限
     * ——AI 时间线常给 0.3~0.6，直接相乘会让音效几乎听不见。
     */
    private fun effectVolume(cueVolume: Float): Float {
        val percent = AppConfig.aloudSoundEffectVolume.coerceIn(0, 100) / 100f
        val userGain = kotlin.math.sqrt(percent)
        val cueGain = cueVolume.coerceIn(0.9f, 1f)
        return (userGain * cueGain).coerceIn(0f, 1f)
    }

    private fun fireCuesUpTo(charOffset: Int) {
        if (pendingCues.isEmpty()) return
        // 音效偏移：正值延后这么多字才响（避免句子刚起就炸响），负值提前
        val shift = runCatching { AppConfig.aloudSoundCueOffsetChars }.getOrDefault(0)
        pendingCues.forEach { cue ->
            val key = cue.segmentIndex.toString() + ":" + cue.effectName + ":" + cue.offsetChars
            if (key in firedCueKeys) return@forEach
            if (cue.offsetChars + shift > charOffset) return@forEach
            firedCueKeys.add(key)
            val file = SoundPackManager.findByName(cue.effectName)
            if (file == null) {
                log("时间线音效缺文件：" + cue.effectName)
                return@forEach
            }
            soundEffect.playFile(file, effectVolume(cue.volume))
            log("时间线触发：" + cue.effectName + " @" + cue.offsetChars + " 字");
        }
    }

    fun onSegmentEnded() {
        if (!attached) return
        pendingCues = emptyList()
    }

    fun pause() {
        // 不用 attached 拦截：音频焦点被抢时即便处于异常状态也要保证配乐停下来。
        bgm.pause()
        log("暂停：配乐与随读暂停")
    }

    fun resume() {
        if (!attached) return
        bgm.resume()
    }

    fun detach() {
        if (!attached) return
        log("卸载：释放音效与配乐");
        attached = false
        timelineJob?.cancel()
        timelineJob = null
        setupJob?.cancel()
        setupJob = null
        timeline = null
        chapterSegments = emptyList()
        pendingCues = emptyList()
        firedCueKeys.clear()
        currentBgmName = null
        bookUrl = null
        chapterIndex = -1
        runCatching { bgm.stop() }
        runCatching { soundEffect.release() }
    }

    fun reload(chapterIndex: Int) {
        if (!attached) return
        attach(bookUrl, if (chapterIndex < 0) 0 else chapterIndex)
    }

    private fun log(message: String) {
        ReadAloudDebugLog.add(TAG, message)
    }

    private companion object {
        const val TAG = "音效"
    }
}

package io.legado.app.help.sound

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.legado.app.constant.AppLog
import io.legado.app.help.tts.ReadAloudDebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * AI 朗读背景音乐播放器。
 *
 * **所有 ExoPlayer 访问都收敛在主线程**：媒体3 会在非主线程访问时直接抛
 * "Player is accessed on the wrong thread"。调用方（朗读引擎、时间线回调）
 * 可能运行在 IO 线程，因此这里每个公开方法都切到 Main，内部状态只在主线程读写。
 */
class BgmPlayer(private val context: Context) {

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var player: ExoPlayer? = null
    private var tracks: List<BgmTrack> = emptyList()
    private var trackIndex = 0
    private var baseVolume = 1f
    private var started = false
    private var fadeJob: Job? = null
    private var released = false
    private var lastTrackStartAt = 0L
    private var minTrackMs = 60_000L

    /** 朗读被暂停/音频焦点被抢走期间，迟到的切曲/起播回调不得把配乐重新拉起。 */
    @Volatile
    private var pausedByOwner = false

    private fun ensurePlayer(): ExoPlayer? {
        if (released) return null
        player?.let { return it }
        val created = ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            volume = 0f
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        ReadAloudDebugLog.add(
                            TAG,
                            "就绪：playing=" + isPlaying + " volume=" + String.format("%.2f", volume) +
                                " 曲目=" + (tracks.getOrNull(trackIndex)?.name ?: "-")
                        )
                    }
                    if (playbackState == Player.STATE_ENDED && started) {
                        playNext()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    AppLog.put("背景音乐播放失败：" + error.errorCodeName, error)
                    ReadAloudDebugLog.add(TAG, "播放失败：" + error.errorCodeName + " " + error.localizedMessage)
                    if (started) playNext()
                }
            })
        }
        player = created
        return created
    }

    fun setTracks(newTracks: List<BgmTrack>, volume: Float) {
        mainScope.launch {
            baseVolume = volume.coerceIn(0f, 1f)
            val usable = newTracks.filter { it.isUsable }
            if (usable == tracks) {
                applyTargetVolume(animated = false)
                return@launch
            }
            tracks = usable
            trackIndex = 0
            if (tracks.isEmpty()) {
                stopInternal()
            } else if (started) {
                playCurrent(immediate = true)
            }
        }
    }

    /**
     * 按章节推进配乐。
     *
     * 幂等：目标曲目与当前曲目相同且正在播放时只校准音量，绝不重头起播。
     * 朗读每个段落都会走到这里，重起会造成「每段音乐都从头开始」。
     */
    /** 单首最少时长：没播够这么久就不切，避免配乐一直在换。 */
    fun setMinTrackDuration(ms: Long) {
        mainScope.launch { minTrackMs = ms.coerceAtLeast(0L) }
    }

    fun startForChapter(chapterIndex: Int) {
        mainScope.launch {
            if (pausedByOwner) return@launch
            if (tracks.isEmpty()) return@launch
            val target = ((chapterIndex % tracks.size) + tracks.size) % tracks.size
            val exo = player
            if (started && target == trackIndex && exo != null && exo.isPlaying) {
                applyTargetVolume(animated = false)
                return@launch
            }
            trackIndex = target
            started = true
            playCurrent(immediate = true)
        }
    }

    /**
     * 按曲目名切换（分段配乐用）：已经在该曲目上播放时不做任何动作，
     * 保证「段落推进只换该换的那一次」，不会每段重头开始。
     */
    fun playTrackByName(name: String) {
        mainScope.launch {
            if (pausedByOwner) return@launch
            val index = tracks.indexOfFirst { it.name == name }
            if (index < 0) {
                ReadAloudDebugLog.add(TAG, "找不到配乐曲目：" + name)
                return@launch
            }
            val exo = player
            if (started && index == trackIndex && exo != null && exo.isPlaying) return@launch
            val playedMs = System.currentTimeMillis() - lastTrackStartAt
            if (started && exo != null && exo.isPlaying && playedMs < minTrackMs) {
                ReadAloudDebugLog.add(
                    TAG,
                    "跳过切曲（已播 " + playedMs + "ms < " + minTrackMs + "ms）：" + name
                )
                return@launch
            }
            trackIndex = index
            started = true
            playCurrent(immediate = true)
            ReadAloudDebugLog.add(TAG, "切曲：" + name)
        }
    }

    fun pause() {
        // 先置暂停标记：音频焦点被第三方抢走时，后台还有 delay 里的切曲/上一段回调，
        // 不挡住它们会在 pause 之后又把 BGM 拉起来。
        pausedByOwner = true
        mainScope.launch {
            if (!started) return@launch
            fadeTo(0f, FADE_OUT_MS) { ensurePlayer()?.pause() }
        }
    }

    fun resume() {
        pausedByOwner = false
        mainScope.launch {
            if (!started || tracks.isEmpty()) return@launch
            val exo = ensurePlayer() ?: return@launch
            if (exo.playbackState == Player.STATE_IDLE) {
                playCurrent(immediate = false)
            } else {
                exo.play()
                applyTargetVolume(animated = true)
            }
        }
    }

    fun stop() {
        pausedByOwner = false
        mainScope.launch { stopInternal() }
    }

    fun release() {
        mainScope.launch {
            stopInternal()
            released = true
            runCatching { player?.release() }
            player = null
            tracks = emptyList()
        }
    }

    private fun stopInternal() {
        started = false
        fadeJob?.cancel()
        fadeJob = null
        runCatching {
            player?.pause()
            player?.clearMediaItems()
            player?.volume = 0f
        }
    }

    private fun playNext() {
        if (tracks.isEmpty()) return
        trackIndex = (trackIndex + 1) % tracks.size
        playCurrent(immediate = false)
    }

    private fun playCurrent(immediate: Boolean) {
        if (pausedByOwner) return
        val track = tracks.getOrNull(trackIndex) ?: return
        val exo = ensurePlayer() ?: return
        val item = buildMediaItem(track) ?: run {
            AppLog.put("背景音乐不可用：" + track.name + " " + track.filePath)
            if (tracks.size > 1) playNext()
            return
        }
        runCatching {
            exo.setMediaItem(item)
            exo.repeatMode = if (track.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            exo.prepare()
            exo.play()
            lastTrackStartAt = System.currentTimeMillis()
            ReadAloudDebugLog.add(
                TAG,
                "起播：" + track.name + " 基准音量=" + String.format("%.2f", baseVolume) +
                    " 曲目音量=" + String.format("%.2f", track.volume)
            )
            if (immediate) {
                applyTargetVolume(animated = false)
            } else {
                exo.volume = 0f
                applyTargetVolume(animated = true)
            }
        }.onFailure {
            AppLog.put("背景音乐起播失败：" + track.name, it)
            if (tracks.size > 1) playNext()
        }
    }

    private fun buildMediaItem(track: BgmTrack): MediaItem? {
        val path = track.filePath
        if (path.isBlank()) return null
        if (path.startsWith("http", true)) return MediaItem.fromUri(path)
        if (!File(path).isFile) return null
        return MediaItem.fromUri(File(path).toURI().toString())
    }

    private fun applyTargetVolume(animated: Boolean) {
        val trackVolume = tracks.getOrNull(trackIndex)?.volume?.coerceIn(0f, 1f) ?: 1f
        val target = (baseVolume * trackVolume).coerceIn(0f, 1f)
        if (animated) {
            fadeTo(target, FADE_MS)
        } else {
            fadeJob?.cancel()
            ensurePlayer()?.volume = target
        }
        ReadAloudDebugLog.add(
            TAG,
            "音量校准：目标=" + String.format("%.2f", target) +
                " 基准=" + String.format("%.2f", baseVolume) +
                " 曲目=" + (tracks.getOrNull(trackIndex)?.name ?: "-")
        )
    }

    /** 淡入淡出同样跑在主线程：延时步进逐步改音量。 */
    private fun fadeTo(target: Float, durationMs: Long, onDone: (() -> Unit)? = null) {
        fadeJob?.cancel()
        val exo = ensurePlayer()
        if (exo == null) {
            onDone?.invoke()
            return
        }
        val from = exo.volume
        if (from == target) {
            onDone?.invoke()
            return
        }
        fadeJob = mainScope.launch {
            val steps = (durationMs / FADE_STEP_MS).coerceAtLeast(1)
            val total = steps.toFloat()
            var step = 1
            while (step <= steps.toInt()) {
                if (!isActive) return@launch
                delay(FADE_STEP_MS)
                ensurePlayer()?.volume = from + (target - from) * (step.toFloat() / total)
                step += 1
            }
            ensurePlayer()?.volume = target
            onDone?.invoke()
        }
    }

    private companion object {
        const val TAG = "配乐"
        const val FADE_MS = 600L
        const val FADE_OUT_MS = 800L
        const val FADE_STEP_MS = 40L
    }
}

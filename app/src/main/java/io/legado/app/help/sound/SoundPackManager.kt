package io.legado.app.help.sound

import io.legado.app.constant.AppLog
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.tts.ReadAloudDebugLog
import io.legado.app.utils.GSON
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import splitties.init.appCtx
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
object SoundPackManager {

    private const val MANIFEST_ASSET = "sound_pack_manifest.json"

    /** 配乐包不参与音效名索引 */
    private const val BGM_PACK_ID = "bgm"
    private const val DOWNLOAD_CONCURRENCY = 3
    private const val TAG = "音效"
    /** 单个音效文件平均大小，仅用于估算剩余体积 */
    private const val AVERAGE_FILE_BYTES = 60_000L

    data class Pack(
        val id: String,
        val name: String,
        val base: String,
        val dir: String,
        val files: List<String>
    ) {
        val total: Int get() = files.size
    }

    data class PackState(
        val pack: Pack,
        val downloaded: Int
    ) {
        val total: Int get() = pack.total
        val finished: Boolean get() = total > 0 && downloaded >= total
        val progressPercent: Int
            get() = if (total <= 0) 0 else (downloaded * 100 / total)
    }

    @Volatile
    private var cachedPacks: List<Pack>? = null

    fun packs(): List<Pack> {
        cachedPacks?.let { return it }
        val parsed = runCatching {
            appCtx.assets.open(MANIFEST_ASSET).use { input ->
                val root = GSON.fromJson(input.reader(Charsets.UTF_8), Manifest::class.java)
                root?.packs.orEmpty().map { raw ->
                    Pack(
                        id = raw.id,
                        name = raw.name,
                        base = raw.base,
                        dir = raw.dir,
                        files = raw.files.orEmpty()
                    )
                }
            }
        }.onFailure {
            AppLog.put("音效包清单读取失败", it)
        }.getOrNull().orEmpty()
        cachedPacks = parsed
        return parsed
    }

    fun pack(id: String): Pack? = packs().firstOrNull { it.id == id }

    fun packDir(packId: String): File = File(AloudSoundPaths.packsDir(), packId)

    fun localFile(pack: Pack, relativePath: String): File =
        File(packDir(pack.id), relativePath)

    fun state(packId: String): PackState? {
        val pack = pack(packId) ?: return null
        val downloaded = pack.files.count { relative ->
            localFile(pack, relative).let { it.isFile && it.length() > 0 }
        }
        return PackState(pack, downloaded)
    }

    fun states(): List<PackState> = packs().mapNotNull { state(it.id) }

    @Volatile
    private var nameIndex: Map<String, File>? = null

    /**
     * 音效名索引：文件名的**归一化形式**映射到本地文件。
     *
     * 素材库命名带「音效」后缀（刀斩密集音效.mp3），而规则标记里是「刀斩密集」，
     * 直接按名字比对永远对不上；归一化时统一去掉「音效/声音/声」与标点空白，
     * 两边就能自然对上。索引只建一次，之后查表是 O(1)（原来每次触发要扫 8856 个文件）。
     */
    private fun index(): Map<String, File> {
        nameIndex?.let { return it }
        val map = HashMap<String, File>()
        val snapshot = SoundFileCache.snapshot()
        if (snapshot != null) {
            // 有清单：直接拼路径，不做 stat（这是朗读时唯一会走的路径）
            packs().forEach { pack ->
                if (pack.id == BGM_PACK_ID) return@forEach
                val relatives = snapshot[pack.id] ?: return@forEach
                relatives.forEach { relative ->
                    val key = normalizeName(
                        relative.substringAfterLast('/').substringBeforeLast('.')
                    )
                    if (key.isNotEmpty()) {
                        map.putIfAbsent(key, localFile(pack, relative))
                    }
                }
            }
        } else {
            // 没有清单才扫一次，并顺手写盘；之后朗读都走上面的快路径
            val collected = HashMap<String, MutableList<String>>()
            packs().forEach { pack ->
                if (pack.id == BGM_PACK_ID) return@forEach
                pack.files.forEach { relative ->
                    val file = localFile(pack, relative)
                    if (!file.isFile || file.length() <= 0) return@forEach
                    collected.getOrPut(pack.id) { mutableListOf() }.add(relative)
                    val key = normalizeName(
                        relative.substringAfterLast('/').substringBeforeLast('.')
                    )
                    if (key.isNotEmpty()) map.putIfAbsent(key, file)
                }
            }
            SoundFileCache.save(collected)
        }
        nameIndex = map
        return map
    }

    /** 朗读侧按名字取文件的快照（不含配乐包）。 */
    fun filesByName(): Map<String, File> = index()

    /**
     * 重新扫描已下载文件并覆写清单。
     * 只在「下载完成」与「切换音效目录」之后调用，绝不在朗读路径上调用。
     */
    fun rebuildFileCache(onDone: (() -> Unit)? = null) {
        downloadScope.launch(Dispatchers.IO) {
            runCatching {
                val collected = HashMap<String, MutableList<String>>()
                packs().forEach { pack ->
                    if (pack.id == BGM_PACK_ID) return@forEach
                    pack.files.forEach { relative ->
                        val file = localFile(pack, relative)
                        if (file.isFile && file.length() > 0) {
                            collected.getOrPut(pack.id) { mutableListOf() }.add(relative)
                        }
                    }
                }
                SoundFileCache.save(collected)
                invalidateNameIndex()
                ReadAloudDebugLog.add(
                    "音效",
                    "文件清单已更新：" + collected.values.sumOf { it.size } + " 个文件"
                )
            }.onFailure { AppLog.put("音效文件清单重建失败", it) }
            onDone?.invoke()
        }
    }

    /** 供挂载时预热，避免首次触发音效时在主路径上扫盘。 */
    fun warmUpIndex() {
        runCatching { index() }
    }

    fun invalidateNameIndex() {
        nameIndex = null
        // 音效包内容变了，本地匹配的倒排索引也要重建，否则新下载的音效匹配不到
        runCatching { LocalSoundMatcher.markDirty() }
    }

    /** 供其他模块复用同一套名字归一规则（本地关键词匹配也按这个对齐）。 */
    fun nameKey(raw: String): String = normalizeName(raw)

    private fun normalizeName(raw: String): String {
        var name = raw.trim()
        listOf("音效", "声音", "声").forEach { suffix ->
            if (name.length > suffix.length && name.endsWith(suffix)) {
                name = name.removeSuffix(suffix)
            }
        }
        return name.replace(Regex("[\\s\\p{Punct}（）【】〔〕·、]"), "").trim()
    }

    /** 按名字在已下载的包里查找音频；名字会做后缀与标点归一。 */
    fun findByName(name: String): File? {
        val key = normalizeName(name)
        if (key.isEmpty()) return null
        return index()[key]
    }

    // ===================== 后台下载调度 =====================

    /** 下载跑在独立 scope 里：关闭对话框、切换页面、Activity 重建都不会中断。 */
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadJobs = ConcurrentHashMap<String, Job>()
    private val progressMap = ConcurrentHashMap<String, PackProgress>()
    private val failureLogged = java.util.concurrent.atomic.AtomicInteger(0)

    data class PackProgress(
        val packId: String,
        val done: Int,
        val total: Int,
        val running: Boolean,
        val failed: Int = 0
    ) {
        val percent: Int get() = if (total <= 0) 0 else done * 100 / total
    }

    fun isRunning(packId: String): Boolean = downloadJobs[packId]?.isActive == true

    fun progress(packId: String): PackProgress? = progressMap[packId]

    /**
     * 启动整包下载（已在跑则忽略）。已存在的文件自动跳过，所以这是天然的断点续传：
     * 中断后再点一次只会补缺的部分。
     */
    fun start(packId: String) {
        val pack = pack(packId) ?: return
        if (isRunning(packId)) return
        ReadAloudDebugLog.add(TAG, "下载开始：" + pack.name + " 共 " + pack.total + " 个文件")
        downloadJobs[packId] = downloadScope.launch {
            val pending = pack.files.count { relative ->
                val file = localFile(pack, relative)
                !(file.isFile && file.length() > 0)
            }
            var done = pack.total - pending
            progressMap[packId] = PackProgress(packId, done, pack.total, true)
            var failed = 0
            val remaining = pack.files.filter { relative ->
                val file = localFile(pack, relative)
                !(file.isFile && file.length() > 0)
            }
            remaining.chunked(DOWNLOAD_CONCURRENCY).forEach { batch ->
                if (!isActive) return@launch
                val results = batch.map { relative ->
                    async { downloadOne(pack, relative) }
                }.awaitAll()
                val ok = results.count { it }
                failed += results.size - ok
                // 只有真正落盘成功才计入进度，否则会出现「显示已完成、实际没文件」
                done += ok
                // 批次之间留一点间隔，降低被素材站限流的概率
                delay(60)
                progressMap[packId] = PackProgress(packId, done.coerceAtMost(pack.total), pack.total, true, failed)
            }
            // 下载结束就把文件清单重算一次：之后朗读直接读清单，不再扫盘
            rebuildFileCache()
            // 结束以磁盘实测为准：rename 失败、权限不足等情况不会虚报完成
            val actual = pack.files.count { relative ->
                val file = localFile(pack, relative)
                file.isFile && file.length() > 0
            }
            progressMap[packId] = PackProgress(packId, actual, pack.total, false, failed)
            ReadAloudDebugLog.add(
                TAG,
                "下载结束：" + pack.name + " 磁盘实测 " + actual + " / " + pack.total +
                    (if (failed > 0) "，本次失败 " + failed + " 个（多为网络或写权限问题），可再次点击补下" else "")
            )
        }
    }

    fun cancel(packId: String) {
        downloadJobs.remove(packId)?.cancel()
        progressMap[packId]?.let { progressMap[packId] = it.copy(running = false) }
    }

    /** 把「已下载数」换算成体积估算，供界面提示下载规模。 */
    fun estimatedRemainingBytes(packId: String): Long {
        val pack = pack(packId) ?: return 0L
        val missing = pack.files.count { relative ->
            val file = localFile(pack, relative)
            !(file.isFile && file.length() > 0)
        }
        return missing * AVERAGE_FILE_BYTES
    }

    private fun downloadOne(pack: Pack, relative: String): Boolean {
        val target = localFile(pack, relative)
        if (target.isFile && target.length() > 0) return true
        // 偶发网络抖动重试一次，仍失败才计入失败
        if (attemptDownload(pack, relative, target)) return true
        return attemptDownload(pack, relative, target)
    }

    private fun attemptDownload(pack: Pack, relative: String, target: File): Boolean {
        val url = pack.base + encodePath(pack.dir + "/" + relative)
        return runCatching {
            if (!target.parentFile!!.exists() && !target.parentFile!!.mkdirs()) {
                AppLog.put("音效目录无法创建：" + target.parentFile?.absolutePath)
                return@runCatching false
            }
            val request = Request.Builder().url(url).build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    logDownloadFailure("HTTP " + response.code, relative)
                    return@use false
                }
                val body = response.body ?: return@use false
                val temp = File(target.parentFile, "${target.name}.tmp")
                body.byteStream().use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                if (temp.length() <= 0) {
                    temp.delete()
                    return@use false
                }
                if (!temp.renameTo(target)) {
                    temp.delete()
                    return@use false
                }
                true
            }
        }.onFailure {
            logDownloadFailure(
                it.javaClass.simpleName + ": " + (it.localizedMessage ?: ""),
                relative
            )
        }.getOrDefault(false)
    }

    /** 失败原因只记前若干条，避免把朗读日志刷爆。 */
    private fun logDownloadFailure(reason: String, relative: String) {
        val count = failureLogged.incrementAndGet()
        if (count <= 12) {
            ReadAloudDebugLog.add(TAG, "下载失败 " + reason + "：" + relative)
        }
        AppLog.put("音效下载失败 " + reason + "：" + relative)
    }

    /** 路径逐段百分号编码，保留分隔符。 */
    private fun encodePath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    private data class Manifest(
        val version: Int = 2,
        val packs: List<RawPack>? = null
    )

    private data class RawPack(
        val id: String = "",
        val name: String = "",
        val base: String = "",
        val dir: String = "",
        val count: Int = 0,
        val files: List<String>? = null
    )
}

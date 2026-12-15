package io.github.erenche.syncclipboard.xposed.sync

internal const val CLIP_URI_READY_TIMEOUT_MS = 10_000L

/** MediaStore 的发布状态未知时不能冒充已发布。普通 provider 不一定提供 SIZE。 */
internal fun clipReady(media: Boolean, pending: Boolean?, bytes: Long?, image: Boolean): Boolean {
    if (media && pending != false) return false
    return !image || bytes != 0L
}

/** 只记录每个阶段的单调时钟差值，不带文件名、URI 或剪贴板内容。 */
internal class ClipTiming(private val now: () -> Long) {
    private val started = now()
    private var waiting: Long? = null
    private var ready: Long? = null
    private var prepared: Long? = null

    fun startWait() { waiting = now() }
    fun endWait() { ready = now() }
    fun endPreparation() { prepared = now() }

    fun report(result: String): String {
        val end = now()
        val beginWait = waiting ?: started
        val endWait = ready ?: end
        val beginUpload = prepared ?: end
        return "ClipUpload result=$result dispatchMs=${beginWait - started} waitMs=${endWait - beginWait} " +
            "prepareMs=${beginUpload - endWait} uploadMs=${end - beginUpload} totalMs=${end - started}"
    }
}

/** 单文件和文件组共享等待预算。查询期间剪贴板也可能被替换或清空。 */
internal suspend fun <T> awaitClipUris(
    uris: List<T>,
    isStale: () -> Boolean,
    elapsedMs: () -> Long,
    awaitOne: suspend (T, Long) -> Boolean
): Boolean {
    val deadline = elapsedMs() + CLIP_URI_READY_TIMEOUT_MS
    for (uri in uris) {
        if (isStale()) return false
        val remaining = deadline - elapsedMs()
        if (remaining <= 0 || !awaitOne(uri, remaining)) return false
    }
    return !isStale()
}

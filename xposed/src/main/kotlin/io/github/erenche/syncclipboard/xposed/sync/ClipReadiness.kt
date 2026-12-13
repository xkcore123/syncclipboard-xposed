package io.github.erenche.syncclipboard.xposed.sync

internal const val CLIP_URI_READY_TIMEOUT_MS = 10_000L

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

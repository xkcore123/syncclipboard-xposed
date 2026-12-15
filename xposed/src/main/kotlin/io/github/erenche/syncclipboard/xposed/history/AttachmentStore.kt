package io.github.erenche.syncclipboard.xposed.history

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.util.HashUtils
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal fun checkAttachmentSize(bytes: Long, expected: Long?, image: Boolean) {
    if (image && bytes == 0L) throw IOException("Empty clipboard image")
    if (expected != null && expected > 0L && bytes != expected) throw IOException("Incomplete clipboard attachment")
}

/** Keep the protocol name intact. Only the private archive leaf has to fit the hash prefix too. */
internal fun archiveFile(directory: File, hash: String, name: String?): File {
    require(hash.isNotBlank() && hash.none { it == '/' || it == '\\' || it == '\u0000' })
    val leaf = name?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
    val prefix = "${hash}_"
    val suffix = if (leaf.isNotBlank() && (prefix + leaf).toByteArray().size <= 255) leaf else {
        val ext = leaf.substringAfterLast('.', "").takeIf { it.length in 1..10 && it.all(Char::isLetterOrDigit) }
        if (ext == null) "file" else "file.$ext"
    }
    return File(directory, prefix + suffix)
}

/** The provider is opened exactly once. Partial data is never visible to history or the uploader. */
internal class AttachmentStore(private val directory: File) {
    fun archive(
        content: ClipboardContent, isStale: () -> Boolean = { false }, open: () -> InputStream?
    ): ClipboardContent {
        val name = requireNotNull(content.fileName).also { require(it.isNotBlank()) }
        val group = content.type == ClipboardContentType.Group
        return stage { temp ->
            val hash = temp.outputStream().buffered().use { out ->
                val input = open() ?: throw IOException("Clipboard attachment unavailable")
                if (group) {
                    // Group hashes and sizes describe the uncompressed entries, not the ZIP.
                    input.use { it.copyTo(out) }
                    requireNotNull(content.profileHash)
                } else HashUtils.computeFileHash(name, input, out)
            }.lowercase()
            val bytes = temp.length()
            if (group) check(bytes > 0) else checkAttachmentSize(bytes, content.fileSize, content.type == ClipboardContentType.Image)
            val destination = archiveFile(directory, hash, name)
            check(!isStale()) { "Clipboard changed during copy" }
            commit(temp, destination)
            content.copy(fileUri = destination.absolutePath, profileHash = hash,
                fileSize = if (group) content.fileSize else bytes)
        }
    }

    fun storeDownload(source: File, hash: String, name: String?): String = stage { temp ->
        val destination = archiveFile(directory, hash, name)
        source.inputStream().use { input -> temp.outputStream().use { input.copyTo(it) } }
        commit(temp, destination)
        destination.absolutePath
    }

    private inline fun <T> stage(write: (File) -> T): T {
        val staging = File(directory, ".staging")
        check(staging.isDirectory || staging.mkdirs() || staging.isDirectory)
        val temp = File.createTempFile("clip-", ".part", staging)
        try {
            return write(temp)
        } finally {
            temp.delete()
        }
    }

    private fun commit(temp: File, destination: File) {
        try {
            Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

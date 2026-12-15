package io.github.erenche.syncclipboard.common.util

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * 哈希工具 — SHA-256 计算，算法与服务器对齐（参考 docs/Hash.md）
 */
object HashUtils {

    /** 计算字符串的 SHA-256（UTF-8 编码，小写十六进制） */
    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(text.toByteArray(Charsets.UTF_8))
        return hashBytes.joinToString("") { "%02x".format(it) }
    }

    /** 流式计算 InputStream 的 SHA-256（64KB 分块，不整块读入内存），小写十六进制 */
    fun sha256(input: InputStream): String = hashStream(input, null)

    private fun hashStream(input: InputStream, copyTo: OutputStream?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        input.use { stream ->
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                copyTo?.write(buffer, 0, n)
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 计算字节数组的 SHA-256（小写十六进制） */
    fun sha256(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(data)
        return hashBytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * 计算文件/图片的 profileHash（与服务器 FileProfile/ImageProfile 对齐）。
     *
     * 服务器规则（Hash.md）：
     *   ContentHash = SHA256(文件字节内容)
     *   Combined    = "文件名|" + UPPERCASE(ContentHash)
     *   Hash        = SHA256(UTF-8(Combined))
     */
    fun computeFileHash(fileName: String, fileBytes: ByteArray): String =
        computeFileHash(fileName, fileBytes.inputStream())

    /** 文件版本（分块流式计算，大文件不整块读入内存） */
    fun computeFileHash(fileName: String, file: File): String =
        computeFileHash(fileName, file.inputStream())

    fun computeFileHash(fileName: String, input: InputStream): String = computeFileHash(fileName, input, null)

    /** 归档时直接对写入的字节计算协议哈希，关闭输入流，输出流由调用方关闭。 */
    fun computeFileHash(fileName: String, input: InputStream, copyTo: OutputStream?): String {
        val contentHash = hashStream(input, copyTo).uppercase()
        val combined = "$fileName|$contentHash"
        return sha256(combined)
    }

    /** 附件必须先归档为可读文件；不能用预览文本代替丢失的文件。 */
    fun computeContentHash(content: ClipboardContent): String {
        if (content.type == ClipboardContentType.Text && !content.hasData) return sha256(content.text)
        require(content.hasData && !content.fileName.isNullOrBlank())
        val file = File(requireNotNull(content.fileUri))
        require(file.isFile && file.canRead()) { "Clipboard attachment unavailable" }
        content.profileHash?.takeIf { it.isNotBlank() }?.let { return it }
        require(content.type != ClipboardContentType.Group) { "Missing group hash" }
        return computeFileHash(content.fileName, file)
    }
}

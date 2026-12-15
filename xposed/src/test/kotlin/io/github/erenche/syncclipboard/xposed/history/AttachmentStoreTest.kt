package io.github.erenche.syncclipboard.xposed.history

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.util.HashUtils
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

class AttachmentStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val store by lazy { AttachmentStore(folder.root) }
    private val shot = ClipboardContent(ClipboardContentType.Image, "", "content://test/1", "截图.jpg", hasData = true)

    private fun assertClean() {
        assertTrue(folder.root.walkTopDown().none { it.isFile && it.extension == "part" })
    }

    @Test fun readsOnceAndUsesTheSameBytesForArchiveAndHash() {
        var opened = 0
        val bytes = ByteArray(135_123) { it.toByte() }
        val archived = store.archive(shot.copy(fileSize = 0L)) {
            check(++opened == 1)
            bytes.inputStream()
        }
        assertEquals(1, opened)
        assertEquals(bytes.size.toLong(), archived.fileSize)
        assertEquals(HashUtils.computeFileHash("截图.jpg", bytes), archived.profileHash)
        assertArrayEquals(bytes, File(archived.fileUri!!).readBytes())
        assertClean()
    }

    @Test fun missingEmptyOrShortImageCannotProduceAnArchive() {
        assertThrows(IOException::class.java) { store.archive(shot) { null } }
        assertThrows(IOException::class.java) { store.archive(shot) { byteArrayOf().inputStream() } }
        assertThrows(IOException::class.java) { store.archive(shot.copy(fileSize = 55)) { "short".byteInputStream() } }
        assertFalse(folder.root.walkTopDown().any { it.isFile })
    }

    @Test fun interruptedAndCancelledCopiesKeepPreviousArchiveIntact() {
        val archived = store.archive(shot) { "original".byteInputStream() }
        val path = File(archived.fileUri!!)
        assertThrows(IOException::class.java) {
            store.archive(shot) {
                object : InputStream() {
                    var read = false
                    override fun read(): Int {
                        if (read) throw IOException("interrupted")
                        read = true
                        return 42
                    }
                }
            }
        }
        assertThrows(CancellationException::class.java) { store.archive(shot) { throw CancellationException() } }
        assertThrows(IllegalStateException::class.java) { store.archive(shot, { true }) { "old".byteInputStream() } }
        assertEquals("original", path.readText())
        assertEquals(1, folder.root.walkTopDown().count { it.isFile })
        assertClean()
    }

    @Test fun emptyNonImageFileRemainsValid() {
        val empty = shot.copy(type = ClipboardContentType.File, fileName = "empty.txt")
        val archived = store.archive(empty) { byteArrayOf().inputStream() }
        assertTrue(File(archived.fileUri!!).isFile)
        assertEquals(0L, archived.fileSize)
        assertEquals(HashUtils.computeFileHash("empty.txt", byteArrayOf()), archived.profileHash)
    }

    @Test fun sameNameDoesNotOverwriteDifferentBytesAndReCopyRestoresDeletedArchive() {
        val first = store.archive(shot) { "first".byteInputStream() }
        val second = store.archive(shot) { "second".byteInputStream() }
        assertNotEquals(first.fileUri, second.fileUri)
        val file = File(first.fileUri!!)
        assertEquals("first", file.readText())
        assertTrue(file.delete())
        assertEquals(first, store.archive(shot) { "first".byteInputStream() })
        assertEquals("first", file.readText())
        assertClean()
    }

    @Test fun maxUtf8NameOnlyShortensPrivateLeafIncludingRemoteDownloads() {
        val name = "图".repeat(83) + "12.png"
        assertEquals(255, name.toByteArray().size)
        val bytes = byteArrayOf(1, 2, 3)
        val stored = store.archive(shot.copy(fileName = name)) { bytes.inputStream() }
        assertEquals(name, stored.fileName)
        val hash = HashUtils.computeFileHash(name, bytes)
        assertEquals(hash, stored.profileHash)
        val file = File(stored.fileUri!!)
        assertEquals("${hash}_file.png", file.name)
        assertTrue(file.name.toByteArray().size <= 255)
        val remote = AttachmentStore(folder.newFolder("remote"))
        val downloaded = File(remote.storeDownload(file, hash, name))
        assertEquals(file.name, downloaded.name)
        assertArrayEquals(bytes, downloaded.readBytes())
        assertClean()
    }

    @Test fun groupKeepsEntryHashAndUncompressedSize() {
        val group = shot.copy(type = ClipboardContentType.Group, fileName = "group.zip", fileSize = 200L,
            profileHash = "a".repeat(64))
        val stored = store.archive(group) { byteArrayOf(1, 2).inputStream() }
        assertEquals(group.profileHash, stored.profileHash)
        assertEquals(group.fileSize, stored.fileSize)
        assertEquals(2L, File(stored.fileUri!!).length())
        assertClean()
    }
}

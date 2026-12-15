package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.ClipboardContent
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.HistoryRecordDto
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.model.HistoryRecordUpdateDto
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.xposed.history.AttachmentStore
import io.github.erenche.syncclipboard.xposed.sync.QueuedUpload
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NetworkClientTest {
    @get:Rule val folder = TemporaryFolder()
    @Before fun disableAndroidLogging() { Logger.enabled = false }

    private fun http(status: HttpStatusCode, body: String): HttpClient = HttpClient(MockEngine {
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
    }) { install(ContentNegotiation) { json() } }

    @Test fun invalidAttachmentNeverPublishesAProfile() = runBlocking {
        var requests = 0
        val engine = MockEngine { requests++; respond("") }
        val file = folder.newFile("image.png")
        val shot = ClipboardContent(ClipboardContentType.Image, "", file.path, file.name, hasData = true)
        SyncClipboardHttpClient("https://example.test", httpClient = HttpClient(engine)).use { client ->
            for (bad in listOf(shot, shot.copy(hasData = false), shot.copy(fileUri = null),
                    shot.copy(fileUri = "content://test/unavailable"), shot.copy(fileName = null))) {
                assertTrue(runCatching { client.putContent(bad) }.isFailure)
            }
            file.writeText("short")
            assertTrue(runCatching { client.putContent(shot.copy(fileSize = 100)) }.isFailure)
        }
        assertEquals(0, requests)
    }

    @Test fun offlineRetryUsesArchivedBytesAndOriginalNameBeforePublishing() = runBlocking {
        val name = "图".repeat(83) + "12.png"
        val bytes = byteArrayOf(2, 4, 8)
        val clip = ClipboardContent(ClipboardContentType.Image, "", "content://test/1", name, hasData = true)
        val snapshot = AttachmentStore(folder.root).archive(clip) { bytes.inputStream() }
        val requests = mutableListOf<String>()
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Put, request.method)
            val path = request.url.encodedPath.decodeURLPart()
            requests.add(path)
            if (path == "/file/$name") {
                assertArrayEquals(bytes, request.body.toByteArray())
                respond("", if (requests.size == 1) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK)
            } else {
                val profile = Json.decodeFromString<ProfileDto>(request.body.toByteArray().decodeToString())
                assertEquals(name, profile.dataName)
                assertEquals(snapshot.profileHash, profile.hash)
                assertEquals(3L, profile.size)
                assertTrue(profile.hasData)
                respond("")
            }
        }
        val transport = HttpClient(engine) { install(ContentNegotiation) { json() } }
        SyncClipboardHttpClient("https://example.test", httpClient = transport).use { client ->
            assertTrue(runCatching { client.putContent(snapshot) }.isFailure)
            assertEquals(listOf("/file/$name"), requests)
            val persisted = Json.encodeToString(QueuedUpload.serializer(), QueuedUpload(snapshot))
            val replay = Json.decodeFromString<QueuedUpload>(persisted)
            client.putContent(replay.content)
        }
        assertEquals(listOf("/file/$name", "/file/$name", "/SyncClipboard.json"), requests)
    }

    @Test fun historyMultipartNeverUsesTheInternalShortenedName() = runBlocking {
        val name = "图".repeat(83) + "12.png"
        val file = folder.newFile("private_file.png").apply { writeText("img") }
        val dto = HistoryRecordDto("abc", ClipboardContentType.Image, name, hasData = true, attachmentName = name)
        val response = Json.encodeToString(HistoryRecordDto.serializer(), dto)
        assertFalse(response.contains("attachmentName"))
        var posted = false
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Post) {
                val body = request.body.toByteArray().decodeToString()
                assertTrue(body.contains("filename=\"$name\""))
                assertFalse(body.contains(file.name))
                posted = true
            }
            respond(response, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val transport = HttpClient(engine) { install(ContentNegotiation) { json() } }
        SyncClipboardHttpClient("https://example.test", httpClient = transport).use { client ->
            assertNotNull(client.uploadHistoryRecord(dto, file.path))
        }
        assertTrue(posted)
    }

    @Test fun authenticationAndMissingEndpointAreNotSuccess() = runBlocking {
        for (status in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.NotFound)) {
            SyncClipboardHttpClient("https://example.test", httpClient = http(status, "{}")).use {
                assertNotNull(runCatching { it.testConnection() }.exceptionOrNull())
            }
        }
    }

    @Test fun unrelatedHttpServerIsNotAClipboardServer() = runBlocking {
        SyncClipboardHttpClient("https://example.test", httpClient = http(HttpStatusCode.OK, "<html>hello</html>")).use {
            assertNotNull(runCatching { it.testConnection() }.exceptionOrNull())
        }
    }

    @Test fun clipboardProtocolResponsePasses() = runBlocking {
        val body = """{"type":"Text","hash":"abc","text":"hello","hasData":false}"""
        SyncClipboardHttpClient("https://example.test", httpClient = http(HttpStatusCode.OK, body)).use { it.testConnection() }
    }

    @Test fun queryHistoryRecordsIgnoresUnknownServerFields() = runBlocking {
        val body = """[{"tags":["work"],"title":"note","hash":"abc","text":"hello","type":"Text","createTime":"2026-11-28T08:00:00+00:00","lastModified":"2026-11-28T08:00:00+00:00","lastAccessed":"2026-11-28T08:00:00+00:00","starred":false,"pinned":false,"size":5,"hasData":false,"version":1,"isDeleted":false}]"""
        SyncClipboardHttpClient("https://example.test", httpClient = http(HttpStatusCode.OK, body)).use {
            val records = it.queryHistoryRecords(page = 1)
            assertEquals(1, records.size)
            assertEquals("abc", records.first().hash)
            assertEquals("hello", records.first().text)
        }
    }

    private suspend fun patch(status: HttpStatusCode, body: String) =
        SyncClipboardHttpClient("https://example.test", httpClient = http(status, body)).use {
            it.updateHistoryRecord(ClipboardContentType.Text, "abc",
                HistoryRecordUpdateDto(isDelete = true, version = 4, pinned = false))
        }

    @Test fun patchAcceptsOfficialCompactSuccessAndConflict() = runBlocking {
        val body = """{"tags":[],"title":null,"isDelete":true,"version":5,"pinned":true,"starred":false,"lastAccessed":"2026-12-10T00:00:00Z"}"""
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.Conflict)) {
            val result = checkNotNull(patch(status, body))
            assertEquals("abc", result.hash)
            assertEquals(ClipboardContentType.Text, result.type)
            assertEquals(5, result.version)
            assertEquals(true, result.isDeleted)
            assertEquals(true, result.pinned)
            assertEquals(false, result.starred)
            assertEquals("2026-12-10T00:00:00Z", result.lastAccessed)
        }
    }

    @Test fun patchKeepsFullRecordAndEmptySuccessSemantics() = runBlocking {
        val full = """{"hash":"abc","type":"Text","text":"note","isDeleted":true,"version":6}"""
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.Conflict)) {
            assertEquals("note", patch(status, full)?.text)
        }
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.NoContent)) {
            val result = checkNotNull(patch(status, ""))
            assertEquals(4, result.version)
            assertEquals(true, result.isDeleted)
        }
        assertNull(patch(HttpStatusCode.NotFound, ""))
    }

    @Test fun patchDoesNotAcknowledgeFailureOrMalformedPayload() = runBlocking {
        for ((status, body) in listOf(HttpStatusCode.Conflict to "", HttpStatusCode.OK to "{}",
            HttpStatusCode.OK to """{"message":"error"}""", HttpStatusCode.OK to "invalid",
            HttpStatusCode.InternalServerError to "")) {
            assertTrue(runCatching { patch(status, body) }.isFailure)
        }
        val offline = HttpClient(MockEngine { throw java.net.SocketTimeoutException() })
        SyncClipboardHttpClient("https://example.test", httpClient = offline).use {
            assertTrue(runCatching {
                it.updateHistoryRecord(ClipboardContentType.Text, "abc", HistoryRecordUpdateDto(isDelete = true))
            }.isFailure)
        }
    }

    @Test fun closingClientCancelsItsResources() {
        val transport = http(HttpStatusCode.OK, "{}")
        SyncClipboardHttpClient("https://example.test", httpClient = transport).close()
        assertFalse(transport.coroutineContext[Job]!!.isActive)
    }

    @Test fun validWebdavResponsePasses() = runBlocking {
        WebDAVClient("https://example.test/dav", "user", "password", http(HttpStatusCode.MultiStatus, "")).use {
            it.testConnection()
        }
    }

    @Test fun webdavChecksPropfindInsteadOfOrdinaryHttpSuccess() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals("PROPFIND", request.method.value)
            assertEquals("0", request.headers["Depth"])
            assertNotNull(request.headers[HttpHeaders.Authorization])
            respond("", HttpStatusCode.OK)
        }
        WebDAVClient("https://example.test/dav", "user", "password", HttpClient(engine)).use {
            assertNotNull(runCatching { it.testConnection() }.exceptionOrNull())
        }
    }

    @Test fun webdavDownloadChecksLengthAndPreservesExistingFile() = runBlocking {
        val destination = folder.newFile("existing")
        destination.writeText("old")
        val engine = MockEngine { respond("short", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "100")) }
        WebDAVClient("https://example.test/dav", "user", "password", HttpClient(engine)).use {
            assertNotNull(runCatching { it.downloadFile("a b.txt", destination.path) }.exceptionOrNull())
        }
        assertEquals("old", destination.readText())
        assertEquals(1, folder.root.listFiles()!!.size)
    }

    @Test fun webdavDownloadStreamsAndReportsProgress() = runBlocking {
        val destination = folder.newFile("existing")
        val progress = mutableListOf<Float>()
        val engine = MockEngine { request ->
            assertEquals("/dav/file/a%20b.txt", request.url.encodedPath)
            respond("downloaded", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "10"))
        }
        WebDAVClient("https://example.test/dav", "user", "password", HttpClient(engine)).use {
            it.downloadFile("a b.txt", destination.path) { value -> progress.add(value) }
        }
        assertEquals("downloaded", destination.readText())
        assertEquals(1f, progress.last())
    }

    @Test fun webdavHttpErrorDoesNotOverwriteDestination() = runBlocking {
        val destination = folder.newFile("existing")
        destination.writeText("old")
        WebDAVClient("https://example.test", "u", "p", http(HttpStatusCode.Forbidden, "denied")).use {
            assertNotNull(runCatching { it.downloadFile("file", destination.path) }.exceptionOrNull())
        }
        assertEquals("old", destination.readText())
    }
}

package com.huchuan.app.server

import com.huchuan.app.core.FileNameUtils
import com.huchuan.app.core.OutgoingFileSource
import com.huchuan.app.core.PairingManager
import com.huchuan.app.core.Sha256Utils
import com.huchuan.app.core.TransferSessionStore
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class TransferServerTest {
    private class MemorySinkFactory : IncomingFileSinkFactory {
        val committed = linkedMapOf<String, ByteArray>()
        var abortedCount = 0

        override fun create(
            desiredName: String,
            mimeType: String,
            existingNames: Set<String>,
        ): IncomingFileSink {
            val finalName = FileNameUtils.deduplicate(desiredName, existingNames + committed.keys)
            val buffer = ByteArrayOutputStream()
            return object : IncomingFileSink {
                override val finalName: String = finalName
                override fun openOutputStream(): OutputStream = buffer
                override fun commit() {
                    committed[finalName] = buffer.toByteArray()
                }
                override fun abort() {
                    abortedCount++
                }
            }
        }
    }

    private fun setup(
        store: TransferSessionStore,
        pairing: PairingManager,
        sinks: MemorySinkFactory,
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        application {
            configureTransferServer(
                store = store,
                pairingManager = pairing,
                sinkFactory = sinks,
                assetProvider = StaticAssetProvider { path ->
                    if (path == "index.html") {
                        StaticAsset("<html><head></head><body><h1>win-Android互传</h1></body></html>".toByteArray(), "text/html; charset=utf-8")
                    } else null
                },
            )
        }
        block()
    }

    private suspend fun ApplicationTestBuilder.pair(pin: String): String {
        val response = client.post("/api/pair") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$pin"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val setCookie = response.headers[HttpHeaders.SetCookie].orEmpty()
        assertTrue(setCookie.contains("$SESSION_COOKIE_NAME="))
        assertTrue(setCookie.contains("Max-Age=$SESSION_COOKIE_MAX_AGE_SEC", ignoreCase = true))
        return setCookie.substringAfter("$SESSION_COOKIE_NAME=").substringBefore(";")
    }

    @Test
    fun servesStaticIndexAndProtectsApiWithSession() {
        val store = TransferSessionStore("TestPhone")
        val pairing = PairingManager()
        val sinks = MemorySinkFactory()
        setup(store, pairing, sinks) {
            val indexRes = client.get("/")
            assertEquals(HttpStatusCode.OK, indexRes.status)
            assertEquals("nosniff", indexRes.headers["X-Content-Type-Options"])
            val html = indexRes.bodyAsText()
            assertTrue(html.contains("win-Android互传"))
            assertTrue(html.contains("""<meta name="hc-mode" content="lan">"""))
            val etag = indexRes.headers[HttpHeaders.ETag].orEmpty()
            assertTrue(etag.startsWith("\"") && etag.endsWith("\""))

            val cachedRes = client.get("/") {
                header(HttpHeaders.IfNoneMatch, etag)
            }
            assertEquals(HttpStatusCode.NotModified, cachedRes.status)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/state").status)

            val pingOpt = client.options("/api/ping")
            assertEquals(HttpStatusCode.NoContent, pingOpt.status)
            assertEquals("true", pingOpt.headers["Access-Control-Allow-Private-Network"])

            val pingRes = client.get("/api/ping")
            assertEquals(HttpStatusCode.OK, pingRes.status)
            assertEquals("*", pingRes.headers[HttpHeaders.AccessControlAllowOrigin])
            assertEquals("true", pingRes.headers["Access-Control-Allow-Private-Network"])
            assertTrue(pingRes.bodyAsText().contains("\"ok\":true"))

            val badPair = client.post("/api/pair") {
                contentType(ContentType.Application.Json)
                setBody("""{"code":"${if (pairing.pinCode == "000000") "111111" else "000000"}"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, badPair.status)

            val cookie = pair(pairing.pinCode)
            val msgRes = client.post("/api/messages") {
                header(HttpHeaders.Cookie, "$SESSION_COOKIE_NAME=$cookie")
                contentType(ContentType.Application.Json)
                setBody("""{"content":"hello pc"}""")
            }
            assertEquals(HttpStatusCode.Created, msgRes.status)
            assertEquals(1, store.snapshot.value.messages.size)
        }
    }

    @Test
    fun handlesUploadDedupeEmptyPathTraversalAndShaMismatch() {
        val store = TransferSessionStore("TestPhone")
        val pairing = PairingManager()
        val sinks = MemorySinkFactory()
        setup(store, pairing, sinks) {
            val cookie = pair(pairing.pinCode)
            val data = "测试文件内容".toByteArray(StandardCharsets.UTF_8)
            val expectedSha = Sha256Utils.sha256Hex(data)
            val encodedName = URLEncoder.encode("../../测试.txt", StandardCharsets.UTF_8.name())

            val first = client.post("/api/files/upload") {
                header(HttpHeaders.Cookie, "$SESSION_COOKIE_NAME=$cookie")
                header("X-File-Name", encodedName)
                header("X-File-Size", data.size.toString())
                header("X-Sha256", expectedSha)
                setBody(data)
            }
            assertEquals(HttpStatusCode.Created, first.status)
            assertArrayEquals(data, sinks.committed["测试.txt"])

            val second = client.post("/api/files/upload") {
                header(HttpHeaders.Cookie, "$SESSION_COOKIE_NAME=$cookie")
                header("X-File-Name", encodedName)
                header("X-File-Size", data.size.toString())
                setBody(data)
            }
            assertEquals(HttpStatusCode.Created, second.status)
            assertArrayEquals(data, sinks.committed["测试 (1).txt"])

            val empty = client.post("/api/files/upload") {
                header(HttpHeaders.Cookie, "$SESSION_COOKIE_NAME=$cookie")
                header("X-File-Name", "empty.bin")
                header("X-File-Size", "0")
                setBody(ByteArray(0))
            }
            assertEquals(HttpStatusCode.Created, empty.status)
            assertArrayEquals(ByteArray(0), sinks.committed["empty.bin"])

            val badSha = client.post("/api/files/upload") {
                header(HttpHeaders.Cookie, "$SESSION_COOKIE_NAME=$cookie")
                header("X-File-Name", "bad.bin")
                header("X-Sha256", "deadbeef")
                setBody(data)
            }
            assertEquals(HttpStatusCode.UnprocessableEntity, badSha.status)
            assertTrue(sinks.abortedCount >= 1)
            assertTrue("bad.bin" !in sinks.committed)
        }
    }

    @Test
    fun streamsOutgoingDownloadAndSupportsCancelLookup() {
        val store = TransferSessionStore("TestPhone")
        val pairing = PairingManager()
        val sinks = MemorySinkFactory()
        val payload = "hello from android".toByteArray(StandardCharsets.UTF_8)
        val sha = Sha256Utils.sha256Hex(payload)
        val file = store.registerOutgoingFile(
            name = "笔记.txt",
            mimeType = "text/plain",
            sizeBytes = payload.size.toLong(),
            sha256 = sha,
            source = OutgoingFileSource { ByteArrayInputStream(payload) },
        )

        setup(store, pairing, sinks) {
            val cookie = pair(pairing.pinCode)
            val res = client.get("/api/files/${file.id}/download") {
                header(HttpHeaders.Cookie, "$SESSION_COOKIE_NAME=$cookie")
            }
            assertEquals(HttpStatusCode.OK, res.status)
            assertEquals(sha, res.headers["X-Sha256"])
            assertEquals("nosniff", res.headers["X-Content-Type-Options"])
            assertTrue(res.headers[HttpHeaders.ContentDisposition].orEmpty().contains("filename*=UTF-8''"))
            assertArrayEquals(payload, res.readBytes())

            assertEquals(
                HttpStatusCode.NotFound,
                client.delete("/api/transfers/non-existent") {
                    header(HttpHeaders.Cookie, "$SESSION_COOKIE_NAME=$cookie")
                }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.delete("/api/transfers/${file.id}") {
                    header(HttpHeaders.Cookie, "$SESSION_COOKIE_NAME=$cookie")
                }.status,
            )
        }
    }
}

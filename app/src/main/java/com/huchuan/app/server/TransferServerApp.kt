package com.huchuan.app.server

import com.huchuan.app.core.Direction
import com.huchuan.app.core.ErrorResponse
import com.huchuan.app.core.PairRequest
import com.huchuan.app.core.PairResponse
import com.huchuan.app.core.PairResult
import com.huchuan.app.core.PairingManager
import com.huchuan.app.core.PingResponse
import com.huchuan.app.core.SendMessageRequest
import com.huchuan.app.core.Sha256Utils
import com.huchuan.app.core.TransferSessionStore
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Duration

const val SESSION_COOKIE_NAME = "hc_session"
const val SESSION_COOKIE_MAX_AGE_SEC = 30L * 24L * 3600L
private const val MAX_MESSAGE_LENGTH = 100_000

private val serverJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

fun Application.configureTransferServer(
    store: TransferSessionStore,
    pairingManager: PairingManager,
    sinkFactory: IncomingFileSinkFactory,
    assetProvider: StaticAssetProvider,
    onPaired: (() -> Unit)? = null,
) {
    install(ContentNegotiation) {
        json(serverJson)
    }
    install(WebSockets) {
        pingPeriod = Duration.ofSeconds(15)
        timeout = Duration.ofSeconds(30)
        maxFrameSize = 1024L * 1024L
        masking = false
    }

    routing {
        get("/") { serveAsset(call, assetProvider, "index.html") }
        get("/styles.css") { serveAsset(call, assetProvider, "styles.css") }
        get("/app.js") { serveAsset(call, assetProvider, "app.js") }
        get("/helpers.js") { serveAsset(call, assetProvider, "helpers.js") }
        get("/remote.js") { serveAsset(call, assetProvider, "remote.js") }
        get("/remote-protocol.js") { serveAsset(call, assetProvider, "remote-protocol.js") }
        get("/favicon.ico") { call.respond(HttpStatusCode.NoContent) }

        options("/api/ping") {
            applyPingCorsHeaders(call)
            call.respond(HttpStatusCode.NoContent)
        }

        get("/api/ping") {
            applyPingCorsHeaders(call)
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respond(
                HttpStatusCode.OK,
                PingResponse(ok = true, deviceName = store.deviceName),
            )
        }

        post("/api/pair") {
            val request = runCatching { call.receive<PairRequest>() }.getOrNull()
            if (request == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("请求格式错误"))
                return@post
            }

            val result = when {
                !request.token.isNullOrBlank() -> pairingManager.pairWithToken(request.token)
                !request.code.isNullOrBlank() -> pairingManager.pairWithCode(request.code)
                else -> {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("请提供配对码或令牌"))
                    return@post
                }
            }

            when (result) {
                is PairResult.Success -> {
                    call.response.cookies.append(
                        name = SESSION_COOKIE_NAME,
                        value = result.sessionToken,
                        maxAge = SESSION_COOKIE_MAX_AGE_SEC,
                        path = "/",
                        httpOnly = true,
                        extensions = mapOf("SameSite" to "Strict"),
                    )
                    onPaired?.invoke()
                    call.respond(
                        HttpStatusCode.OK,
                        PairResponse(
                            sessionToken = result.sessionToken,
                            deviceName = store.deviceName,
                        ),
                    )
                }
                is PairResult.Invalid -> {
                    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("配对码或令牌无效"))
                }
                is PairResult.Locked -> {
                    call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErrorResponse(
                            error = "尝试次数过多，请 ${result.retryAfterSec} 秒后再试",
                            retryAfterSec = result.retryAfterSec,
                        ),
                    )
                }
            }
        }

        get("/api/state") {
            if (!requireSession(call, pairingManager)) return@get
            call.respond(HttpStatusCode.OK, store.snapshot.value)
        }

        post("/api/messages") {
            if (!requireSession(call, pairingManager)) return@post
            val body = runCatching { call.receive<SendMessageRequest>() }.getOrNull()
            val content = body?.content?.trim().orEmpty()
            if (content.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("消息内容不能为空"))
                return@post
            }
            if (content.length > MAX_MESSAGE_LENGTH) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("消息内容过长"))
                return@post
            }
            val msg = store.addMessage(Direction.PC_TO_PHONE, content)
            call.respond(HttpStatusCode.Created, msg)
        }

        post("/api/files/upload") {
            if (!requireSession(call, pairingManager)) return@post
            TransferHandlers.handleUpload(call, store, sinkFactory)
        }

        get("/api/files/{id}/download") {
            if (!requireSession(call, pairingManager)) return@get
            val id = call.parameters["id"].orEmpty()
            TransferHandlers.handleDownload(call, store, id)
        }

        delete("/api/transfers/{id}") {
            if (!requireSession(call, pairingManager)) return@delete
            val id = call.parameters["id"].orEmpty()
            if (store.cancelTransfer(id)) {
                call.respond(HttpStatusCode.OK, mapOf("cancelled" to true))
            } else {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("未找到对应传输任务"))
            }
        }

        webSocket("/ws") {
            val token = call.request.cookies[SESSION_COOKIE_NAME]
                ?: call.request.queryParameters["session"]
            if (!pairingManager.isValidSession(token)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized"))
                return@webSocket
            }
            store.events.collect { event ->
                send(Frame.Text(serverJson.encodeToString(event)))
            }
        }
    }
}

private suspend fun serveAsset(
    call: ApplicationCall,
    provider: StaticAssetProvider,
    path: String,
) {
    val asset = provider.load(path)
    if (asset == null) {
        call.respond(HttpStatusCode.NotFound, ErrorResponse("资源不存在"))
        return
    }
    val bytes = if (path == "index.html") {
        injectServerModeMeta(asset.bytes, "lan")
    } else {
        asset.bytes
    }
    val etag = "\"${Sha256Utils.sha256Hex(bytes).substring(0, 16)}\""
    call.response.header("X-Content-Type-Options", "nosniff")
    call.response.header(HttpHeaders.CacheControl, "no-cache")
    call.response.header(HttpHeaders.ETag, etag)
    val ifNoneMatch = call.request.header(HttpHeaders.IfNoneMatch)
    if (ifNoneMatch == etag) {
        call.respond(HttpStatusCode.NotModified)
        return
    }
    call.respondBytes(
        bytes = bytes,
        contentType = ContentType.parse(asset.contentType),
        status = HttpStatusCode.OK,
    )
}

private fun injectServerModeMeta(html: ByteArray, mode: String): ByteArray {
    val text = html.toString(Charsets.UTF_8)
    if (text.contains("""name="hc-mode"""")) return html
    val meta = """  <meta name="hc-mode" content="$mode">"""
    val idx = text.indexOf("</head>")
    return if (idx >= 0) {
        (text.substring(0, idx) + meta + "\n" + text.substring(idx)).toByteArray(Charsets.UTF_8)
    } else {
        html
    }
}

private fun applyPingCorsHeaders(call: ApplicationCall) {
    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
    call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, OPTIONS")
    call.response.header(HttpHeaders.AccessControlAllowHeaders, "Content-Type")
    call.response.header("Access-Control-Allow-Private-Network", "true")
}

private suspend fun requireSession(
    call: ApplicationCall,
    pairingManager: PairingManager,
): Boolean {
    val bearer = call.request.header(HttpHeaders.Authorization)
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.substring(7)
        ?.trim()
    val token = call.request.cookies[SESSION_COOKIE_NAME] ?: bearer
    if (pairingManager.isValidSession(token)) return true

    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("未配对或会话已过期"))
    return false
}

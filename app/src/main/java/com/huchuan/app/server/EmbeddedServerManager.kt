package com.huchuan.app.server

import com.huchuan.app.core.PairingManager
import com.huchuan.app.core.TransferSessionStore
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import java.io.IOException
import java.net.BindException

class EmbeddedServerManager(
    private val store: TransferSessionStore,
    private val pairingManager: PairingManager,
    private val sinkFactory: IncomingFileSinkFactory,
    private val assetProvider: StaticAssetProvider,
    private val portRange: IntRange = 8080..8090,
    private val onPaired: (() -> Unit)? = null,
) {
    private var engine: ApplicationEngine? = null

    @Volatile
    var boundPort: Int? = null
        private set

    fun start(): Int {
        stop()
        var lastError: Throwable? = null
        for (port in portRange) {
            try {
                val created = embeddedServer(
                    factory = CIO,
                    port = port,
                    host = "0.0.0.0",
                ) {
                    configureTransferServer(
                        store = store,
                        pairingManager = pairingManager,
                        sinkFactory = sinkFactory,
                        assetProvider = assetProvider,
                        onPaired = onPaired,
                    )
                }
                created.start(wait = false)
                engine = created
                boundPort = port
                return port
            } catch (e: BindException) {
                lastError = e
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw IOException("端口 ${portRange.first}..${portRange.last} 均被占用", lastError)
    }

    fun stop() {
        runCatching {
            (engine as? CIOApplicationEngine)?.stop(gracePeriodMillis = 300, timeoutMillis = 1_000)
                ?: engine?.stop(gracePeriodMillis = 300, timeoutMillis = 1_000)
        }
        engine = null
        boundPort = null
    }
}

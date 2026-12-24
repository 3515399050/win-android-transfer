package com.huchuan.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.huchuan.app.core.Direction
import com.huchuan.app.remote.QrScanParser
import com.huchuan.app.remote.RemoteSessionManager
import com.huchuan.app.remote.ScannedQrTarget
import com.huchuan.app.service.ServiceStateHolder
import com.huchuan.app.service.TransferForegroundService
import com.huchuan.app.storage.AndroidOutgoingFileReader
import com.huchuan.app.ui.QrScannerDialog
import com.huchuan.app.ui.TransferScreen
import com.huchuan.app.ui.TransferTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val isPreparingFiles = mutableStateOf(false)
    private val errorBanner = mutableStateOf<String?>(null)
    private val showQrScanner = mutableStateOf(false)
    private var pendingScanPreferLan = true

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            showQrScanner.value = true
        } else {
            errorBanner.value = "需要相机权限才能扫码连接电脑"
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Service runs foreground regardless; notification shows if granted. */ }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            ensureServiceStarted()
            enqueueOutgoingFiles(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceStateHolder.initPersistence(this)
        RemoteSessionManager.loadSavedServerUrl(this)
        RemoteSessionManager.autoConnectIfBound(this, preferLan = true)
        requestNotificationPermissionIfNeeded()
        handleIncomingShareIntent(intent)

        setContent {
            val serverState by ServiceStateHolder.serverState.collectAsState()
            val remoteState by RemoteSessionManager.state.collectAsState()
            val snapshot by ServiceStateHolder.store.snapshot.collectAsState()
            TransferTheme {
                TransferScreen(
                    serverState = serverState,
                    remoteState = remoteState,
                    snapshot = snapshot,
                    isPreparingFiles = isPreparingFiles.value,
                    errorBanner = errorBanner.value,
                    onToggleServer = { toggleServer() },
                    onRefreshIp = { ServiceStateHolder.refreshIps() },
                    onResetLanPairing = { ServiceStateHolder.resetLanPairing() },
                    onStartRemote = { url -> RemoteSessionManager.start(this, url) },
                    onStopRemote = { RemoteSessionManager.stop() },
                    onScanQrClick = { preferLan -> openQrScanner(preferLan) },
                    onReconnectBound = { preferLan -> RemoteSessionManager.reconnectBound(this, preferLan) },
                    onUnbindPc = { RemoteSessionManager.unbind(this) },
                    onPickFiles = { filePickerLauncher.launch(arrayOf("*/*")) },
                    onSendText = { text ->
                        errorBanner.value = null
                        if (!RemoteSessionManager.sendMessage(text)) {
                            ensureServiceStarted()
                            ServiceStateHolder.store.addMessage(Direction.PHONE_TO_PC, text)
                        }
                    },
                    onCancelTransfer = { id -> ServiceStateHolder.store.cancelTransfer(id) },
                )
                if (showQrScanner.value) {
                    QrScannerDialog(
                        lifecycleOwner = this@MainActivity,
                        onQrScanned = { raw -> handleScannedQr(raw) },
                        onDismiss = { showQrScanner.value = false },
                    )
                }
            }
        }
    }

    private fun openQrScanner(preferLan: Boolean) {
        errorBanner.value = null
        pendingScanPreferLan = preferLan
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            showQrScanner.value = true
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun handleScannedQr(raw: String) {
        showQrScanner.value = false
        when (val parsed = QrScanParser.parse(raw)) {
            is ScannedQrTarget.BindComputer -> {
                errorBanner.value = null
                RemoteSessionManager.bindByQr(
                    context = this,
                    rawServerUrl = parsed.serverUrl,
                    pairKey = parsed.pairKey,
                    preferLan = pendingScanPreferLan,
                )
            }
            is ScannedQrTarget.SignalingRoom -> {
                errorBanner.value = null
                RemoteSessionManager.joinByQr(
                    context = this,
                    rawServerUrl = parsed.serverUrl,
                    roomCode = parsed.roomCode,
                    preferLan = pendingScanPreferLan,
                )
            }
            is ScannedQrTarget.Invalid -> {
                errorBanner.value = parsed.reason
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun toggleServer() {
        errorBanner.value = null
        if (ServiceStateHolder.serverState.value.running) {
            TransferForegroundService.stop(this)
        } else {
            TransferForegroundService.start(this)
        }
    }

    private fun ensureServiceStarted() {
        if (!RemoteSessionManager.isConnected() && !ServiceStateHolder.serverState.value.running) {
            TransferForegroundService.start(this)
        }
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                if (streamUri != null) {
                    ensureServiceStarted()
                    enqueueOutgoingFiles(listOf(streamUri))
                } else if (!sharedText.isNullOrEmpty()) {
                    ensureServiceStarted()
                    ServiceStateHolder.store.addMessage(Direction.PHONE_TO_PC, sharedText)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = IntentCompat.getParcelableArrayListExtra(
                    intent,
                    Intent.EXTRA_STREAM,
                    Uri::class.java,
                ).orEmpty()
                if (uris.isNotEmpty()) {
                    ensureServiceStarted()
                    enqueueOutgoingFiles(uris)
                }
            }
        }
    }

    private fun enqueueOutgoingFiles(uris: List<Uri>) {
        errorBanner.value = null
        isPreparingFiles.value = true
        lifecycleScope.launch {
            val failures = mutableListOf<String>()
            withContext(Dispatchers.IO) {
                uris.forEach { uri ->
                    runCatching {
                        contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                    try {
                        val meta = AndroidOutgoingFileReader.read(applicationContext, uri)
                        val record = ServiceStateHolder.store.registerOutgoingFile(
                            name = meta.name,
                            mimeType = meta.mimeType,
                            sizeBytes = meta.sizeBytes,
                            sha256 = meta.sha256,
                            source = meta.source,
                        )
                        RemoteSessionManager.sendFileIfConnected(record)
                    } catch (e: Exception) {
                        failures.add(e.message ?: "读取文件失败")
                    }
                }
            }
            isPreparingFiles.value = false
            if (failures.isNotEmpty()) {
                errorBanner.value = failures.first()
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

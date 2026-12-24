package com.huchuan.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.huchuan.app.MainActivity
import com.huchuan.app.R
import com.huchuan.app.server.AndroidAssetProvider
import com.huchuan.app.server.EmbeddedServerManager
import com.huchuan.app.storage.MediaStoreFileSinkFactory

class TransferForegroundService : Service() {
    companion object {
        const val ACTION_START = "com.huchuan.app.action.START"
        const val ACTION_STOP = "com.huchuan.app.action.STOP"
        private const val CHANNEL_ID = "transfer_service"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var serverManager: EmbeddedServerManager? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ServiceStateHolder.initPersistence(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTransferServer()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> startTransferServer()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopTransferServer()
        super.onDestroy()
    }

    private fun startTransferServer() {
        if (serverManager?.boundPort != null) {
            ServiceStateHolder.refreshIps()
            return
        }

        val initialNotification = buildNotification("正在启动局域网互传服务...")
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, initialNotification, fgsType)

        acquireWifiLock()
        ServiceStateHolder.initPersistence(this)
        ServiceStateHolder.pairingManager.rotateCodes()

        val manager = EmbeddedServerManager(
            store = ServiceStateHolder.store,
            pairingManager = ServiceStateHolder.pairingManager,
            sinkFactory = MediaStoreFileSinkFactory(applicationContext),
            assetProvider = AndroidAssetProvider(applicationContext),
            onPaired = { ServiceStateHolder.refreshTrustedBrowsers() },
        )

        try {
            val port = manager.start()
            serverManager = manager
            ServiceStateHolder.setRunning(port)
            val ip = ServiceStateHolder.serverState.value.candidateIps.firstOrNull() ?: "局域网IP"
            val pin = ServiceStateHolder.pairingManager.pinCode
            updateNotification("http://$ip:$port  配对码: $pin")
        } catch (t: Throwable) {
            releaseWifiLock()
            ServiceStateHolder.setStopped(error = t.message ?: "启动服务失败")
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopTransferServer() {
        serverManager?.stop()
        serverManager = null
        releaseWifiLock()
        ServiceStateHolder.store.clear()
        ServiceStateHolder.pairingManager.rotateCodes()
        ServiceStateHolder.setStopped()
    }

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(mode, "WinAndroidTransfer::WifiLock").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseWifiLock() {
        wifiLock?.let {
            runCatching { if (it.isHeld) it.release() }
        }
        wifiLock = null
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, TransferForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "停止服务", stopPending)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }
}

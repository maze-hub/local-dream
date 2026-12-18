package io.github.xororz.localdream.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.xororz.localdream.R
import io.github.xororz.localdream.remote.RemoteHostServer
import io.github.xororz.localdream.remote.RemoteProtocol
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Foreground service for the existing Android-to-Android controlled mode. */
class RemoteHostService : Service() {
    private var server: RemoteHostServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, createNotification())

        if (server == null) {
            val newServer = RemoteHostServer(
                port = RemoteProtocol.CONTROL_PORT,
                handler = RemoteApiHandler(applicationContext),
            )
            try {
                newServer.start()
            } catch (e: IOException) {
                Log.e(TAG, "failed to start control server", e)
                updateState(running = false)
                stopSelf()
                return START_NOT_STICKY
            }
            server = newServer
            updateState(running = true)
            try {
                startForegroundService(
                    Intent(this, BackendService::class.java)
                        .setAction(BackendService.ACTION_STANDBY),
                )
            } catch (e: Exception) {
                Log.e(TAG, "failed to bring backend service to standby", e)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        server?.shutdown()
        server = null
        updateState(running = false)
        try {
            startService(
                Intent(this, BackendService::class.java)
                    .setAction(BackendService.ACTION_STOP),
            )
        } catch (e: Exception) {
            Log.e(TAG, "failed to stop backend on host mode exit", e)
        }
    }

    override fun onTimeout(startId: Int) {
        super.onTimeout(startId)
        handleTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        handleTimeout()
    }

    private fun handleTimeout() {
        Log.e(TAG, "foreground service timeout")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Remote Host",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Host mode for remote control"
        }
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        val openAppIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.remote_host_notify_title))
            .setContentText(getString(R.string.remote_host_notify))
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "RemoteHostService"
        private const val CHANNEL_ID = "remote_host_channel"
        private const val NOTIFICATION_ID = 4

        const val ACTION_STOP = "io.github.xororz.localdream.STOP_REMOTE_HOST"
        internal val modeLock = Any()

        private object StateHolder {
            val _isRunning = MutableStateFlow(false)
        }

        val isRunning: StateFlow<Boolean> = StateHolder._isRunning

        private fun updateState(running: Boolean) {
            StateHolder._isRunning.value = running
        }

        fun start(context: Context) {
            synchronized(modeLock) {
                if (WebAccessService.isRunning.value) return
                updateState(true)
                try {
                    context.startForegroundService(
                        Intent(context, RemoteHostService::class.java),
                    )
                } catch (e: Exception) {
                    updateState(false)
                    throw e
                }
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, RemoteHostService::class.java).setAction(ACTION_STOP),
            )
        }

        /** Non-loopback IPv4 addresses of this device, for display. */
        fun localIpAddresses(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nif -> nif.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

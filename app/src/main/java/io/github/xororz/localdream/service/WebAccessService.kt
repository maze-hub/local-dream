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
import io.github.xororz.localdream.batch.BatchGenerationEngine
import io.github.xororz.localdream.batch.BatchJobStatus
import io.github.xororz.localdream.batch.BatchQueueRunner
import io.github.xororz.localdream.batch.StagedImageStore
import io.github.xororz.localdream.remote.DeviceStatusProvider
import io.github.xororz.localdream.remote.WebAccessAuthorizer
import io.github.xororz.localdream.remote.WebAccessServer
import io.github.xororz.localdream.web.BatchWebApi
import io.github.xororz.localdream.web.GenerationParamsWebApi
import io.github.xororz.localdream.web.HistoryWebApi
import io.github.xororz.localdream.web.InputWebApi
import io.github.xororz.localdream.web.ModelWebApi
import io.github.xororz.localdream.web.SettingsWebApi
import io.github.xororz.localdream.web.UpscaleWebApi
import io.github.xororz.localdream.web.WebApiHub
import io.github.xororz.localdream.web.inputLibrary
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

enum class WebAccessStartError {
    HOST_ACTIVE,
    LAN_EXPOSED,
    SERVER_FAILED,
}

/** Explicit, per-device-authorized browser access on one public port. */
class WebAccessService : Service() {
    private var server: WebAccessServer? = null
    private var webStarted = false

    // Owns the batch queues submitted from the page for as long as access runs.
    private var queueScope: CoroutineScope? = null
    private var queue: BatchQueueRunner? = null
    private var stagedImages: StagedImageStore? = null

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
            val control = RemoteApiHandler(applicationContext)
            val statusProvider = DeviceStatusProvider(applicationContext)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runner = BatchQueueRunner(
                scope,
                BatchGenerationEngine(applicationContext, control),
                onFinished = { queue ->
                    // The person may have looked away while a long batch ran.
                    CompletionNotifier.batchFinished(
                        applicationContext,
                        queue.jobs.count { it.status == BatchJobStatus.DONE },
                        queue.jobs.count { it.status == BatchJobStatus.FAILED },
                        fromWeb = true,
                    )
                },
            )
            val images = StagedImageStore(File(cacheDir, "batch_staging"), IMAGE_LIMIT_BYTES, STAGING_LIMIT_BYTES)
            images.deleteLeftovers()
            // The source pictures sent from browsers outlive the queues they
            // were uploaded for, until the owner removes them.
            val inputs = inputLibrary(applicationContext)
            inputs.load()
            queueScope = scope
            queue = runner
            stagedImages = images
            val api = WebApiHub(
                listOf(
                    BatchWebApi(applicationContext, runner, images, inputs),
                    ModelWebApi(applicationContext, scope),
                    HistoryWebApi(applicationContext),
                    SettingsWebApi(applicationContext),
                    GenerationParamsWebApi(applicationContext),
                    InputWebApi(applicationContext, inputs),
                    UpscaleWebApi(applicationContext, control, runner),
                ),
            )
            val newServer = WebAccessServer(
                port = PORT,
                handler = control,
                deviceStatus = {
                    statusProvider.snapshot(
                        backend = control.status(),
                        npuActive = control.currentModelUsesNpu(),
                    ).put("queue", queueSummary(runner))
                },
                authorizer = StateHolder.authorizer,
                webPage = { assets.open("web/index.html").use { it.readBytes() } },
                api = api,
                // The page's own script and style files, by name only.
                staticFile = { name ->
                    runCatching { assets.open("web/$name").use { it.readBytes() } }.getOrNull()
                },
            )
            try {
                newServer.start()
            } catch (e: IOException) {
                Log.e(TAG, "failed to start web server", e)
                StateHolder._startError.value = WebAccessStartError.SERVER_FAILED
                updateState(false)
                stopSelf()
                return START_NOT_STICKY
            }
            server = newServer
            webStarted = true
            updateState(true)
            try {
                startService(
                    Intent(this, BackendService::class.java)
                        .setAction(BackendService.ACTION_RECONFIGURE),
                )
            } catch (e: Exception) {
                Log.e(TAG, "failed to reconfigure backend for web access", e)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        // The queues belonged to this web session: stop them before the backend
        // they run on is torn down below, and drop the images they were given.
        queue?.shutdown()
        stagedImages?.clear()
        queueScope?.cancel()
        queue = null
        stagedImages = null
        queueScope = null
        server?.shutdown()
        server = null
        updateState(false)
        if (webStarted) {
            try {
                startService(
                    Intent(this, BackendService::class.java)
                        .setAction(BackendService.ACTION_STOP),
                )
            } catch (e: Exception) {
                Log.e(TAG, "failed to stop backend on web access exit", e)
            }
        }
        webStarted = false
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
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Web Access", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Authorized LAN browser access"
            },
        )
    }

    private fun createNotification(): Notification {
        val openAppIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.web_access_notify_title))
            .setContentText(getString(R.string.web_access_notify))
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    openAppIntent,
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "WebAccessService"
        private const val CHANNEL_ID = "web_access_channel"
        private const val NOTIFICATION_ID = 5
        const val PORT = 8899
        const val ACTION_STOP = "io.github.xororz.localdream.STOP_WEB_ACCESS"

        // One uploaded image, and all images waiting for a queue, at most this big.
        private const val IMAGE_LIMIT_BYTES = 32L * 1024 * 1024
        private const val STAGING_LIMIT_BYTES = 1024L * 1024 * 1024

        private object StateHolder {
            val _isRunning = MutableStateFlow(false)
            val _startError = MutableStateFlow<WebAccessStartError?>(null)
            val authorizer = WebAccessAuthorizer()
        }

        val isRunning: StateFlow<Boolean> = StateHolder._isRunning
        val startError: StateFlow<WebAccessStartError?> = StateHolder._startError
        val pendingClient = StateHolder.authorizer.pendingClient

        val allowedClientCount: Int
            get() = StateHolder.authorizer.allowedCount

        private fun updateState(running: Boolean) {
            StateHolder._isRunning.value = running
        }

        /** The queue in a few fields, for the device-status card. */
        private fun queueSummary(runner: BatchQueueRunner): JSONObject {
            val status = runner.status ?: return JSONObject().put("active", false)
            val finished = status.jobs.count {
                it.status != BatchJobStatus.PENDING && it.status != BatchJobStatus.RUNNING
            }
            return JSONObject().apply {
                put("active", status.isActive)
                put("state", status.state.name.lowercase())
                put("done", finished)
                put("total", status.jobs.size)
                put("rest_remaining", status.restRemainingSeconds)
            }
        }

        fun start(context: Context) {
            synchronized(RemoteHostService.modeLock) {
                when {
                    RemoteHostService.isRunning.value -> {
                        StateHolder._startError.value = WebAccessStartError.HOST_ACTIVE
                    }

                    context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
                        .getBoolean("listen_on_all_addresses", false) -> {
                        StateHolder._startError.value = WebAccessStartError.LAN_EXPOSED
                    }

                    else -> {
                        StateHolder._startError.value = null
                        updateState(true)
                        try {
                            context.startForegroundService(Intent(context, WebAccessService::class.java))
                        } catch (e: Exception) {
                            updateState(false)
                            throw e
                        }
                    }
                }
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, WebAccessService::class.java).setAction(ACTION_STOP),
            )
        }

        fun resolveClient(ip: String, allow: Boolean) {
            if (allow) StateHolder.authorizer.allow(ip) else StateHolder.authorizer.deny(ip)
        }

        fun clearStartError() {
            StateHolder._startError.value = null
        }
    }
}

package io.github.xororz.localdream.batch

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Kinds of queued work, named as the web UI labels them. */
object BatchKind {
    const val TXT2IMG = "txt2img"
    const val IMG2IMG = "img2img"
    const val INPAINT = "inpaint"
    const val EDIT = "edit"
    const val ULTRAFIX = "ultrafix"
}

/** An image the browser uploaded, already stored on this device. */
data class StagedImage(val id: String, val file: File, val bytes: Long, val mime: String)

/** Parameters every job of one queue shares. */
data class BatchSettings(
    val modelId: String,
    // Size the backend is started for: the output size, or the model's canvas
    // for a queue of UltraFix jobs, whose images decide each request size.
    val width: Int,
    val height: Int,
    val steps: Int,
    val cfg: Float,
    val scheduler: String,
    val denoiseStrength: Float,
    val aspectRatio: String?,
    val useOpenCl: Boolean,
    val referenceImages: List<StagedImage>,
    // Pause after each finished job, for cooling down; 0 disables it.
    val restSeconds: Int,
    // UltraFix (tiled img2img repair of a whole image) runs every job with
    // its own step count and with denoise expressed as a number of steps.
    val ultrafix: Boolean = false,
    val ultrafixSteps: Int = 10,
    val ultrafixDenoiseSteps: Int = 4,
)

/**
 * One queued generation; [prompt] and [negativePrompt] are fully resolved.
 * A job may carry several pictures: a base [image] for img2img, a [mask]
 * for inpaint, and any number of [referenceImages] for the models that edit
 * with references. The queue's own references are added to them.
 */
data class BatchJob(
    val label: String,
    val kind: String,
    val prompt: String,
    val negativePrompt: String,
    // null lets the backend pick one.
    val seed: Long?,
    val width: Int,
    val height: Int,
    val image: StagedImage?,
    val mask: StagedImage? = null,
    val referenceImages: List<StagedImage> = emptyList(),
)

data class BatchJobResult(val historyId: Long, val seed: Long, val width: Int, val height: Int)

interface BatchEngine {
    /** Makes the backend serve the queue's model; throws when it cannot. */
    suspend fun prepare(settings: BatchSettings)

    /**
     * Runs [job] to completion. [preview] of [onProgress] is the backend's
     * latest step image as base64, or null when it sends none.
     */
    suspend fun run(
        job: BatchJob,
        settings: BatchSettings,
        onProgress: (step: Int, totalSteps: Int, preview: String?) -> Unit,
    ): BatchJobResult

    /** Aborts the request of the job that is running now, if any. */
    fun abort()
}

enum class BatchJobStatus { PENDING, RUNNING, DONE, FAILED, CANCELLED }

/** Live state of one job; read by polling threads while the queue mutates it. */
class BatchJobState(val job: BatchJob) {
    @Volatile
    var status: BatchJobStatus = BatchJobStatus.PENDING
        internal set

    @Volatile
    var progress: Float = 0f
        internal set

    @Volatile
    var step: Int = 0
        internal set

    @Volatile
    var totalSteps: Int = 0
        internal set

    @Volatile
    var result: BatchJobResult? = null
        internal set

    @Volatile
    var error: String? = null
        internal set

    @Volatile
    var durationMs: Long = 0L
        internal set

    // Start of this attempt, used to report its live per-step pace.
    @Volatile
    var startedAtMs: Long? = null
        internal set
}

enum class BatchState {
    PREPARING,
    RUNNING,
    RESTING,
    PAUSED,
    COMPLETED,
    CANCELLED,
}

/** Live state of the one queue a device runs at a time. */
class BatchStatus internal constructor(val settings: BatchSettings, jobs: List<BatchJob>) {
    // Replaced, never mutated, so a reader always sees a consistent list.
    @Volatile
    var jobs: List<BatchJobState> = jobs.map { BatchJobState(it) }
        internal set

    @Volatile
    var state: BatchState = BatchState.PREPARING
        internal set

    // Index of the running job in [jobs], or -1.
    @Volatile
    var currentIndex: Int = -1
        internal set

    // Base64 JPEG of the running job's latest step, null between jobs.
    @Volatile
    var preview: String? = null
        internal set

    @Volatile
    var restRemainingSeconds: Int = 0
        internal set

    // Why a queue stopped before its jobs ran (backend failed to start, ...).
    @Volatile
    var message: String? = null
        internal set

    val isActive: Boolean
        get() = state == BatchState.PREPARING || state == BatchState.RUNNING ||
            state == BatchState.RESTING || state == BatchState.PAUSED
}

/**
 * Runs the jobs of one queue in order on [engine]: prepare once, then each
 * job, resting for the configured time between two jobs. The queue belongs to
 * the device, so it keeps running when the browser that submitted it goes away.
 *
 * [onFinished] runs once a queue has run to its end, whether or not every job
 * succeeded, so the person can be told it is done. It is not run for a queue
 * that was cancelled.
 */
class BatchQueueRunner(
    private val scope: CoroutineScope,
    private val engine: BatchEngine,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val onFinished: (BatchStatus) -> Unit = {},
) {
    private val lock = Any()
    private var runJob: Job? = null
    private var paused = false
    private var skipRest = false

    @Volatile
    var status: BatchStatus? = null
        private set

    val isActive: Boolean
        get() = status?.isActive == true

    /** Starts [jobs]; false when a queue is already active. */
    fun submit(settings: BatchSettings, jobs: List<BatchJob>): Boolean {
        require(jobs.isNotEmpty()) { "a queue needs at least one job" }
        synchronized(lock) {
            if (status?.isActive == true) return false
            val queue = BatchStatus(settings, jobs)
            paused = false
            skipRest = false
            status = queue
            runJob = scope.launch { execute(queue) }
            return true
        }
    }

    fun pause(): Boolean = synchronized(lock) {
        if (status?.isActive != true || paused) {
            false
        } else {
            paused = true
            true
        }
    }

    fun resume(): Boolean = synchronized(lock) {
        if (status?.isActive != true || !paused) {
            false
        } else {
            paused = false
            true
        }
    }

    fun skipRest(): Boolean = synchronized(lock) {
        if (status?.state != BatchState.RESTING || skipRest) {
            false
        } else {
            skipRest = true
            true
        }
    }

    fun cancel(): Boolean = synchronized(lock) {
        val queue = status ?: return false
        if (!queue.isActive) return false
        cancelLocked(queue)
        true
    }

    /** Drops a job that has not started; false when [index] is not one. */
    fun remove(index: Int): Boolean = synchronized(lock) {
        val queue = status ?: return false
        if (!queue.isActive || index !in queue.jobs.indices) return false
        val job = queue.jobs[index]
        if (job.status != BatchJobStatus.PENDING) return false
        val remaining = queue.jobs.toMutableList().apply { removeAt(index) }
        val nothingLeft = remaining.none { it.status == BatchJobStatus.PENDING }
        if (nothingLeft && remaining.all { it.status != BatchJobStatus.RUNNING }) {
            // Removing the last waiting job simply ends the queue, as running
            // out of jobs would have.
            finishLocked(queue, BatchState.COMPLETED)
            runJob?.cancel()
        } else if (nothingLeft) {
            // Nothing is left to rest for; the running job still finishes.
            skipRest = true
        }
        queue.jobs = remaining
        true
    }

    /** Re-runs the jobs that failed or were cancelled, as a new queue. */
    fun retryFailed(): Boolean {
        val previous = status ?: return false
        if (previous.isActive) return false
        val again = previous.jobs.filter {
            it.status == BatchJobStatus.FAILED || it.status == BatchJobStatus.CANCELLED
        }
        if (again.isEmpty()) return false
        return submit(previous.settings, again.map { it.job })
    }

    /** Stops the queue; called when the web access that owned it ends. */
    fun shutdown() {
        cancel()
    }

    private fun cancelLocked(queue: BatchStatus) {
        paused = false
        skipRest = true
        engine.abort()
        queue.jobs.forEach {
            if (it.status == BatchJobStatus.PENDING || it.status == BatchJobStatus.RUNNING) {
                it.status = BatchJobStatus.CANCELLED
                it.error = CANCELLED_MESSAGE
            }
        }
        finishLocked(queue, BatchState.CANCELLED)
        runJob?.cancel()
    }

    private fun finishLocked(queue: BatchStatus, state: BatchState): Boolean {
        // cancel() may already have closed the queue while its job was aborting.
        if (status !== queue || !queue.isActive) return false
        queue.jobs.forEach {
            if (it.status == BatchJobStatus.PENDING) {
                it.status = BatchJobStatus.CANCELLED
                it.error = NOT_RUN_MESSAGE
            }
        }
        queue.state = state
        queue.currentIndex = -1
        queue.restRemainingSeconds = 0
        queue.preview = null
        return true
    }

    private suspend fun execute(queue: BatchStatus) {
        try {
            engine.prepare(queue.settings)
            while (true) {
                val next = nextJob(queue) ?: break
                runOne(queue, next)
                rest(queue)
            }
            complete(queue)
        } catch (e: CancellationException) {
            synchronized(lock) { finishLocked(queue, BatchState.CANCELLED) }
            throw e
        } catch (e: Exception) {
            queue.message = e.message ?: "queue failed"
            complete(queue)
        }
    }

    private fun complete(queue: BatchStatus) {
        val completed = synchronized(lock) { finishLocked(queue, BatchState.COMPLETED) }
        // Not inside the lock: the listener posts a notification. A listener
        // failure must not re-enter this through execute()'s catch and post twice.
        if (completed) onFinished(queue)
    }

    /** The next pending job, marked running; null when none is left. Waits while paused. */
    private suspend fun nextJob(queue: BatchStatus): BatchJobState? {
        while (true) {
            currentCoroutineContext().ensureActive()
            // cancel() or remove() may have closed the queue while this waited.
            if (!queue.isActive) throw CancellationException("queue closed")
            synchronized(lock) {
                if (!paused) {
                    val next = queue.jobs.firstOrNull { it.status == BatchJobStatus.PENDING }
                    if (next != null) {
                        next.status = BatchJobStatus.RUNNING
                        queue.currentIndex = queue.jobs.indexOf(next)
                        queue.state = BatchState.RUNNING
                        return next
                    }
                    return null
                }
            }
            queue.state = BatchState.PAUSED
            sleeper(PAUSE_POLL_MS)
        }
    }

    private suspend fun runOne(queue: BatchStatus, job: BatchJobState) {
        val started = clock()
        job.startedAtMs = started
        queue.preview = null
        try {
            val result = engine.run(job.job, queue.settings) { step, total, preview ->
                job.step = step
                job.totalSteps = total
                job.progress = if (total > 0) (step.toFloat() / total).coerceIn(0f, 1f) else 0f
                queue.preview = preview
            }
            job.result = result
            job.progress = 1f
            job.status = BatchJobStatus.DONE
        } catch (e: CancellationException) {
            job.status = BatchJobStatus.CANCELLED
            if (job.error == null) job.error = CANCELLED_MESSAGE
            throw e
        } catch (e: Exception) {
            // cancel() already closed a job whose request it aborted.
            if (job.status == BatchJobStatus.RUNNING) {
                job.status = BatchJobStatus.FAILED
                job.error = e.message ?: "generation failed"
            }
        } finally {
            job.durationMs = clock() - started
            queue.preview = null
            queue.currentIndex = -1
        }
    }

    private suspend fun rest(queue: BatchStatus) {
        val seconds = queue.settings.restSeconds
        synchronized(lock) {
            if (seconds <= 0 || paused || skipRest) return
            if (queue.jobs.none { it.status == BatchJobStatus.PENDING }) return
            queue.state = BatchState.RESTING
        }
        val end = clock() + seconds * 1000L
        try {
            while (true) {
                val remaining = end - clock()
                if (remaining <= 0 || skipRest || paused || !queue.isActive) break
                queue.restRemainingSeconds = ((remaining + 999) / 1000).toInt()
                sleeper(minOf(REST_TICK_MS, remaining))
            }
        } finally {
            queue.restRemainingSeconds = 0
            // A paused queue waits in nextJob() instead; it reports that state itself.
            if (queue.state == BatchState.RESTING) queue.state = BatchState.RUNNING
        }
    }

    private companion object {
        // How often a paused queue and a rest wake up to re-check their flags.
        const val PAUSE_POLL_MS = 200L
        const val REST_TICK_MS = 250L
        const val CANCELLED_MESSAGE = "已取消"
        const val NOT_RUN_MESSAGE = "未执行"
    }
}

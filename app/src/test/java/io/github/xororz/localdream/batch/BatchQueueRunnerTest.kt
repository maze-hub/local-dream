package io.github.xororz.localdream.batch

import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the real queue with a fake engine. The clock only moves when the
 * queue sleeps, so rests and pauses take no wall-clock time and are exact.
 */
class BatchQueueRunnerTest {
    private class Engine : BatchEngine {
        val prepared = Collections.synchronizedList(mutableListOf<BatchSettings>())
        val runs = Collections.synchronizedList(mutableListOf<String>())
        val progress = mutableListOf<Triple<Int, Int, String?>>()
        var failFor: String? = null
        var duringRun: (() -> Unit)? = null
        var block: CompletableDeferred<Unit>? = null
        var aborted = 0

        override suspend fun prepare(settings: BatchSettings) {
            prepared += settings
        }

        override suspend fun run(
            job: BatchJob,
            settings: BatchSettings,
            onProgress: (step: Int, totalSteps: Int, preview: String?) -> Unit,
        ): BatchJobResult {
            runs += job.label
            duringRun?.invoke()
            onProgress(1, 2, "cHJldmlldw==")
            block?.await()
            failFor?.takeIf { job.label == it }?.let { throw BatchFailure("engine said no for $it") }
            onProgress(2, 2, null)
            return BatchJobResult(runs.size.toLong(), job.seed ?: 0L, job.width, job.height)
        }

        override fun abort() {
            aborted += 1
            block?.complete(Unit)
        }
    }

    private class Clock {
        var now = 1_000L
        val sleeps = mutableListOf<Long>()
        var onSleep: ((Long) -> Unit)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine = Engine()
    private val clock = Clock()
    private val runner = BatchQueueRunner(
        scope,
        engine,
        clock = { clock.now },
        sleeper = { ms ->
            clock.sleeps += ms
            clock.now += ms
            clock.onSleep?.invoke(ms)
        },
    )

    private fun settings(restSeconds: Int = 0) = BatchSettings(
        modelId = "m",
        width = 512,
        height = 512,
        steps = 20,
        cfg = 7f,
        scheduler = "dpm",
        denoiseStrength = 0.6f,
        aspectRatio = null,
        useOpenCl = false,
        referenceImages = emptyList(),
        restSeconds = restSeconds,
    )

    private fun job(label: String) = BatchJob(label, BatchKind.TXT2IMG, "p", "", null, 512, 512, null)

    private fun awaitEnd(target: BatchQueueRunner = runner) = runBlocking {
        withTimeout(5_000) {
            while (target.status?.isActive == true) delay(5)
        }
    }

    private fun statuses() = runner.status!!.jobs.map { it.status }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun runsJobsInOrderAndRestsOnlyBetweenThem() {
        assertTrue(runner.submit(settings(restSeconds = 3), listOf(job("a"), job("b"), job("c"))))
        awaitEnd()

        assertEquals(listOf("a", "b", "c"), engine.runs)
        assertEquals(1, engine.prepared.size)
        assertEquals(listOf(BatchJobStatus.DONE, BatchJobStatus.DONE, BatchJobStatus.DONE), statuses())
        assertEquals(BatchState.COMPLETED, runner.status!!.state)
        // Two rests of three seconds each: after a and after b, not after c.
        assertEquals(6_000L, clock.sleeps.sum())
        assertEquals(3L, runner.status!!.jobs[2].result!!.historyId)
        assertEquals(2, runner.status!!.jobs[0].step)
        assertEquals(1f, runner.status!!.jobs[0].progress)
        assertNull(runner.status!!.preview)
    }

    @Test
    fun aFailedJobDoesNotStopTheQueue() {
        engine.failFor = "b"
        runner.submit(settings(), listOf(job("a"), job("b"), job("c")))
        awaitEnd()

        assertEquals(listOf("a", "b", "c"), engine.runs)
        assertEquals(
            listOf(BatchJobStatus.DONE, BatchJobStatus.FAILED, BatchJobStatus.DONE),
            statuses(),
        )
        assertEquals("engine said no for b", runner.status!!.jobs[1].error)
        assertEquals(BatchState.COMPLETED, runner.status!!.state)
        assertNull(runner.status!!.message)
    }

    @Test
    fun cancelAbortsTheRunningJobAndClosesTheWaitingOnes() {
        engine.block = CompletableDeferred()
        runner.submit(settings(), listOf(job("a"), job("b")))
        runBlocking { withTimeout(5_000) { while (engine.runs.isEmpty()) delay(5) } }
        engine.block = null

        assertTrue(runner.cancel())
        awaitEnd()

        assertEquals(1, engine.aborted)
        assertEquals(listOf("a"), engine.runs)
        assertEquals(listOf(BatchJobStatus.CANCELLED, BatchJobStatus.CANCELLED), statuses())
        assertEquals(BatchState.CANCELLED, runner.status!!.state)
        assertFalse(runner.isActive)
        // Cancelling again, or pausing a closed queue, changes nothing.
        assertFalse(runner.cancel())
        assertFalse(runner.pause())
    }

    @Test
    fun pauseHoldsTheNextJobUntilResume() {
        val seenWhenResumed = IntArray(1)
        engine.duringRun = {
            if (engine.runs.size == 1) runner.pause()
        }
        var polls = 0
        clock.onSleep = {
            polls += 1
            if (polls == 3) {
                seenWhenResumed[0] = engine.runs.size
                assertTrue(runner.resume())
            }
        }
        runner.submit(settings(), listOf(job("a"), job("b")))
        awaitEnd()

        assertEquals(1, seenWhenResumed[0])
        assertEquals(listOf("a", "b"), engine.runs)
        assertEquals(BatchState.COMPLETED, runner.status!!.state)
        assertEquals(3, polls)
    }

    @Test
    fun skippingARestEndsItEarlyAndPausingAppliesAfterTheCurrentJob() {
        clock.onSleep = { if (clock.sleeps.size == 1) assertTrue(runner.skipRest()) }
        runner.submit(settings(restSeconds = 10), listOf(job("a"), job("b")))
        awaitEnd()
        // One tick, then the rest was skipped; no rest before the only other job's end.
        assertTrue(clock.sleeps.sum() < 10_000L)
        assertEquals(listOf("a", "b"), engine.runs)

        val second = BatchQueueRunner(
            scope,
            engine,
            clock = { clock.now },
            sleeper = { ms -> clock.now += ms },
        )
        engine.duringRun = { if (engine.runs.size == 3) second.pause() }
        second.submit(settings(restSeconds = 5), listOf(job("c"), job("d")))
        runBlocking { withTimeout(5_000) { while (second.status?.isActive == true && second.status?.state != BatchState.PAUSED) delay(5) } }
        // A paused queue does not rest: it waits for "resume" instead.
        assertEquals(BatchState.PAUSED, second.status!!.state)
        assertTrue(second.resume())
        runBlocking { withTimeout(5_000) { while (second.status?.isActive == true) delay(5) } }
        assertEquals(listOf("c", "d"), engine.runs.subList(2, 4))
    }

    @Test
    fun removingAPendingJobSkipsItWithoutStoppingTheOthers() {
        val gate = CompletableDeferred<Unit>()
        engine.block = gate
        runner.submit(settings(), listOf(job("a"), job("b"), job("c")))
        runBlocking { withTimeout(5_000) { while (engine.runs.isEmpty()) delay(5) } }
        engine.block = null

        assertTrue(runner.remove(1))
        assertFalse(runner.remove(0)) // running: cannot be removed
        assertFalse(runner.remove(9))
        gate.complete(Unit)
        awaitEnd()

        assertEquals(listOf("a", "c"), engine.runs)
        assertEquals(2, runner.status!!.jobs.size)
        assertEquals("c", runner.status!!.jobs[1].job.label)
    }

    @Test
    fun removingTheLastWaitingJobEndsTheQueueWhileItRests() {
        engine.duringRun = { if (engine.runs.size == 1) Unit }
        clock.onSleep = { if (clock.sleeps.size == 1) assertTrue(runner.remove(1)) }
        runner.submit(settings(restSeconds = 30), listOf(job("a"), job("b")))
        awaitEnd()

        assertEquals(listOf("a"), engine.runs)
        assertEquals(BatchState.COMPLETED, runner.status!!.state)
        assertEquals(0, runner.status!!.restRemainingSeconds)
    }

    @Test
    fun aSecondQueueWaitsForTheFirstAndRetryRequeuesWhatDidNotFinish() {
        engine.failFor = "b"
        assertTrue(runner.submit(settings(), listOf(job("a"), job("b"))))
        assertFalse(runner.submit(settings(), listOf(job("z"))))
        awaitEnd()

        engine.failFor = null
        assertTrue(runner.retryFailed())
        assertEquals(listOf("b"), runner.status!!.jobs.map { it.job.label })
        // Not "is pending" here: the rerun starts at once and may already be over.
        awaitEnd()
        assertFalse(runner.retryFailed())
        assertEquals(BatchJobStatus.DONE, runner.status!!.jobs[0].status)
    }

    @Test
    fun aFailingPreparationClosesTheQueueWithTheReason() {
        val failing = object : BatchEngine {
            override suspend fun prepare(settings: BatchSettings) = throw BatchFailure("no backend")
            override suspend fun run(
                job: BatchJob,
                settings: BatchSettings,
                onProgress: (step: Int, totalSteps: Int, preview: String?) -> Unit,
            ): BatchJobResult = error("no job may run")
            override fun abort() = Unit
        }
        val local = BatchQueueRunner(scope, failing, clock = { clock.now }, sleeper = { clock.now += it })
        local.submit(settings(), listOf(job("a"), job("b")))
        awaitEnd(local)

        assertEquals(BatchState.COMPLETED, local.status!!.state)
        assertEquals("no backend", local.status!!.message)
        assertNotNull(local.status!!.jobs[0].error)
        assertTrue(local.status!!.jobs.all { it.status == BatchJobStatus.CANCELLED })
    }

    @Test
    fun submitRequiresAtLeastOneJob() {
        var thrown = false
        try {
            runner.submit(settings(), emptyList())
        } catch (expected: IllegalArgumentException) {
            thrown = true
        }
        assertTrue(thrown)
        assertNull(runner.status)
    }

    @Test
    fun theCompletionListenerSeesTheOutcomeButNotACancellation() {
        val finished = mutableListOf<Pair<Int, Int>>()
        val listening = BatchQueueRunner(
            scope,
            engine,
            clock = { clock.now },
            sleeper = { clock.now += it },
            onFinished = { queue ->
                finished += queue.jobs.count { it.status == BatchJobStatus.DONE } to
                    queue.jobs.count { it.status == BatchJobStatus.FAILED }
            },
        )
        engine.failFor = "b"
        listening.submit(settings(), listOf(job("a"), job("b"), job("c")))
        runBlocking { withTimeout(5_000) { while (listening.status?.isActive != false) delay(5) } }
        assertEquals(listOf(2 to 1), finished)

        listening.submit(settings(), listOf(job("d")))
        assertTrue(listening.cancel())
        awaitEnd()
        assertEquals(listOf(2 to 1), finished)
    }
}

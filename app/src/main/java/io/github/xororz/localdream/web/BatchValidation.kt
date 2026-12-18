package io.github.xororz.localdream.web

import io.github.xororz.localdream.data.AppPreferences
import io.github.xororz.localdream.data.GenerationDefaults
import io.github.xororz.localdream.remote.WebApiException

/**
 * Bounds of what a submitted queue may ask for. Each function throws a
 * [WebApiException] the page shows as is.
 */
internal object BatchValidation {
    const val MAX_JOBS = 200
    const val MAX_STEPS = 200

    // The backend stores seeds as unsigned 32-bit values.
    const val MAX_SEED = 4294967295L

    // Same list as the scheduler picker on the run screen.
    private val SCHEDULERS = setOf(
        "dpm", "dpm_karras", "dpm_sde", "dpm_sde_karras",
        "euler", "euler_karras", "euler_a", "euler_a_karras", "lcm",
    )
    private val ASPECT_RATIO = Regex("""[1-9]\d{0,2}:[1-9]\d{0,2}""")

    fun jobCount(count: Int) {
        if (count !in 1..MAX_JOBS) fail("任务数量需在 1 到 $MAX_JOBS 之间")
    }

    fun size(width: Int, height: Int) {
        if (width !in 64..2048 || height !in 64..2048) fail("宽度和高度必须是 64 至 2048 之间的整数")
    }

    fun steps(value: Int) {
        if (value !in 1..MAX_STEPS) fail("采样步数需在 1 到 $MAX_STEPS 之间")
    }

    fun cfg(value: Double) {
        if (!value.isFinite() || value !in 0.0..30.0) fail("CFG 强度需在 0 到 30 之间")
    }

    fun denoise(value: Double) {
        if (!value.isFinite() || value !in 0.0..1.0) fail("去噪强度需在 0 到 1 之间")
    }

    fun restSeconds(value: Int) {
        if (value !in 0..AppPreferences.MAX_BATCH_REST_SECONDS) {
            fail("任务间隔需在 0 到 ${AppPreferences.MAX_BATCH_REST_SECONDS} 秒之间")
        }
    }

    // UltraFix runs a few steps and states its denoise as a step count; the
    // bounds are those of the run screen's sliders.
    fun ultrafixSteps(value: Int) {
        if (value !in GenerationDefaults.ULTRAFIX_STEPS_MIN.toInt()..GenerationDefaults.ULTRAFIX_STEPS_MAX.toInt()) {
            fail("UltraFix 步数需在 1 到 ${GenerationDefaults.ULTRAFIX_STEPS_MAX.toInt()} 之间")
        }
    }

    fun ultrafixDenoiseSteps(value: Int) {
        if (value !in 0..GenerationDefaults.ULTRAFIX_DENOISE_STEPS_MAX) {
            fail("UltraFix 去噪步数需在 0 到 ${GenerationDefaults.ULTRAFIX_DENOISE_STEPS_MAX} 之间")
        }
    }

    fun seed(value: Long) {
        if (value !in 0..MAX_SEED) fail("随机种子需在 0 到 $MAX_SEED 之间")
    }

    fun scheduler(value: String) {
        if (value !in SCHEDULERS) fail("不支持的调度器：$value")
    }

    /** null means "no aspect padding"; anything else must be `width:height`. */
    fun aspectRatio(value: String?) {
        if (value != null && !ASPECT_RATIO.matches(value)) fail("宽高比格式应为 16:9")
    }

    private fun fail(message: String): Nothing = throw WebApiException(400, message)
}

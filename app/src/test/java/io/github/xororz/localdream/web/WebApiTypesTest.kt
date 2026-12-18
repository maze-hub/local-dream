package io.github.xororz.localdream.web

import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.parseQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WebApiTypesTest {
    private fun refuses(action: () -> Unit): WebApiException = assertThrows(WebApiException::class.java, action)

    @Test
    fun queryStringsAreDecodedAndBadEscapesKept() {
        assertEquals(emptyMap<String, String>(), parseQuery("/api/history"))
        assertEquals(emptyMap<String, String>(), parseQuery("/api/history?"))
        assertEquals(
            mapOf("q" to "a b", "model" to "x_y", "empty" to "", "bad" to "%zz"),
            parseQuery("/api/history?q=a%20b&model=x_y&empty=&bad=%zz&&"),
        )
    }

    @Test
    fun queueBoundsAreEnforcedAtBothEnds() {
        BatchValidation.jobCount(1)
        BatchValidation.jobCount(BatchValidation.MAX_JOBS)
        assertEquals(400, refuses { BatchValidation.jobCount(0) }.code)
        refuses { BatchValidation.jobCount(BatchValidation.MAX_JOBS + 1) }

        BatchValidation.size(64, 2048)
        refuses { BatchValidation.size(63, 512) }
        refuses { BatchValidation.size(512, 2049) }

        BatchValidation.steps(1)
        BatchValidation.steps(200)
        refuses { BatchValidation.steps(0) }
        refuses { BatchValidation.steps(201) }

        BatchValidation.cfg(0.0)
        BatchValidation.cfg(30.0)
        refuses { BatchValidation.cfg(30.5) }
        refuses { BatchValidation.cfg(Double.NaN) }

        BatchValidation.denoise(0.0)
        BatchValidation.denoise(1.0)
        refuses { BatchValidation.denoise(1.01) }
        refuses { BatchValidation.denoise(Double.POSITIVE_INFINITY) }

        BatchValidation.restSeconds(0)
        BatchValidation.restSeconds(3600)
        refuses { BatchValidation.restSeconds(-1) }
        refuses { BatchValidation.restSeconds(3601) }

        BatchValidation.seed(0)
        BatchValidation.seed(4294967295L)
        refuses { BatchValidation.seed(-1) }
        refuses { BatchValidation.seed(4294967296L) }
    }

    @Test
    fun schedulersAndAspectRoundsMustBeKnown() {
        listOf("dpm", "dpm_karras", "lcm", "euler_a_karras").forEach(BatchValidation::scheduler)
        refuses { BatchValidation.scheduler("ddim") }
        refuses { BatchValidation.scheduler("") }

        BatchValidation.aspectRatio(null)
        BatchValidation.aspectRatio("16:9")
        BatchValidation.aspectRatio("1:1")
        refuses { BatchValidation.aspectRatio("") }
        refuses { BatchValidation.aspectRatio("0:1") }
        refuses { BatchValidation.aspectRatio("16:9:1") }
        refuses { BatchValidation.aspectRatio("a:b") }
    }

    @Test
    fun ultrafixStepsStayWithinTheSliders() {
        BatchValidation.ultrafixSteps(1)
        BatchValidation.ultrafixSteps(20)
        refuses { BatchValidation.ultrafixSteps(0) }
        refuses { BatchValidation.ultrafixSteps(21) }

        BatchValidation.ultrafixDenoiseSteps(0)
        BatchValidation.ultrafixDenoiseSteps(10)
        refuses { BatchValidation.ultrafixDenoiseSteps(11) }
        refuses { BatchValidation.ultrafixDenoiseSteps(-1) }
    }

    @Test
    fun modelIdsCannotLeaveTheModelsFolder() {
        assertEquals("MyModel", ModelIds.of(" My Model "))
        assertEquals("dream_shaper-v2(4B)", ModelIds.of("dream_shaper-v2(4B)"))
        assertEquals("我的模型", ModelIds.of("我的模型"))

        listOf("", "   ", ".hidden", "..", "a/b", "a\\b", "a:b", "..\\x").forEach { name ->
            val error = refuses { ModelIds.of(name) }
            assertEquals(400, error.code)
        }
        ModelIds.of("a".repeat(ModelIds.MAX_LENGTH))
        refuses { ModelIds.of("a".repeat(ModelIds.MAX_LENGTH + 1)) }
    }

    @Test
    fun fileNamesArePlainBaseNames() {
        assertEquals("clip_v2.mnn", ModelIds.fileName(" clip_v2.mnn "))
        assertEquals("my weights.bin", ModelIds.fileName("my weights.bin"))
        listOf("", "  ", ".part", "dir/clip.bin", "dir\\clip.bin", "a*b").forEach { name ->
            refuses { ModelIds.fileName(name) }
        }
    }
}

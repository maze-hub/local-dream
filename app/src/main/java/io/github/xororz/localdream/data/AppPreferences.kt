package io.github.xororz.localdream.data

import android.content.Context
import androidx.core.content.edit

/**
 * The app-wide switches kept in the "app_prefs" SharedPreferences. The keys
 * are named here once for the screens that read them with literals and for
 * the web settings page, which reads and writes them by key.
 */
object AppPreferences {
    const val FILE = "app_prefs"

    const val USE_IMG2IMG = "use_img2img"
    const val SHOW_DIFFUSION_PROCESS = "show_diffusion_process"
    const val SHOW_DIFFUSION_STRIDE = "show_diffusion_stride"
    const val ENABLE_LOG_CAPTURE = "enable_log_capture"
    const val ENABLE_TAG_AUTOCOMPLETE = "enable_tag_autocomplete"
    const val SDXL_LOWRAM = "sdxl_lowram"
    const val ANIMA_LOWRAM = "anima_lowram"
    const val ANIMA_SEQ_DIT = "anima_seq_dit"
    const val LISTEN_ON_ALL_ADDRESSES = "listen_on_all_addresses"

    // Seconds to wait after each job of a batch queue, for cooling down.
    const val BATCH_REST_SECONDS = "batch_rest_seconds"
    const val MAX_BATCH_REST_SECONDS = 3600

    fun batchRestSeconds(context: Context): Int = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(BATCH_REST_SECONDS, 0)

    fun setBatchRestSeconds(context: Context, seconds: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit {
            putInt(BATCH_REST_SECONDS, seconds.coerceIn(0, MAX_BATCH_REST_SECONDS))
        }
    }
}

package io.github.xororz.localdream.web

import android.content.Context
import android.net.Uri
import io.github.xororz.localdream.data.BackupFormatException
import io.github.xororz.localdream.data.HistoryBackup
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.remote.WebApiResult
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** History backup zip download, and merging such a zip back in. */
internal class HistoryBackupRoutes(private val context: Context) {
    /** Streams the zip straight to the browser; a failure past the headers just ends it. */
    fun export(favoritesOnly: Boolean): WebApiResult {
        val stats = runBlocking { HistoryBackup.stats(context) }
        val count = if (favoritesOnly) stats.favoriteCount else stats.totalCount
        if (count == 0) {
            return WebApiResult.error(404, if (favoritesOnly) "没有收藏的记录可导出" else "没有记录可导出")
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val headers = mapOf("Content-Disposition" to "attachment; filename=\"LocalDream_history_$stamp.zip\"")
        return WebApiResult.stream("application/zip", -1, headers) { output ->
            runBlocking { HistoryBackup.exportStream(context, favoritesOnly, output) }
        }
    }

    fun import(input: InputStream, declaredBytes: Long): WebApiResult {
        if (declaredBytes == 0L) return WebApiResult.error(400, "没有收到备份文件")
        val temp = File(File(context.cacheDir, "web_backup_import"), "${UUID.randomUUID()}.zip")
        try {
            temp.parentFile?.mkdirs()
            temp.outputStream().use { input.copyTo(it) }
            val installed = runBlocking {
                val repository = ModelRepository.getInstance(context)
                repository.ensureLoaded()
                repository.models.filter { it.isDownloaded }.map { it.id }.toSet()
            }
            val result = runBlocking {
                HistoryBackup.import(context, Uri.fromFile(temp), installed) { _, _ -> }
            }
            return WebApiResult.json(
                200,
                JSONObject().put("ok", true)
                    .put("imported", result.imported)
                    .put("duplicates", result.duplicates)
                    .put("failed", result.failed)
                    .put("orphan_models", JSONArray(result.orphanModelIds.sorted())),
            )
        } catch (e: BackupFormatException) {
            return WebApiResult.error(400, "不是有效的 Local Dream 备份文件")
        } finally {
            temp.delete()
        }
    }
}

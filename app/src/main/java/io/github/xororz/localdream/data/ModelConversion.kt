package io.github.xororz.localdream.data

import android.content.Context
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Copies every file entry of [zip] into [targetDir] under its base name,
 * skipping directories, dotfiles and `__MACOSX` resource forks: a model archive
 * is a flat bag of files whatever folder it was zipped from. Returns the bytes
 * written, reporting each chunk to [onBytes] as it lands.
 *
 * Streams, so an archive handed over a socket never needs to be stored whole.
 * The caller decides when the result counts as a model (the marker file is
 * written after this returns).
 */
internal fun extractFlatZip(zip: InputStream, targetDir: File, onBytes: (Long) -> Unit = {}): Long {
    var total = 0L
    ZipInputStream(zip.buffered()).use { entries ->
        var entry = entries.nextEntry
        while (entry != null) {
            if (!entry.isDirectory) {
                val fileName = entry.name.substringAfterLast('/')
                if (fileName.isNotEmpty() && !fileName.startsWith(".") && !fileName.startsWith("__MACOSX")) {
                    writeEntry(entries, File(targetDir, fileName)) { count ->
                        total += count
                        onBytes(count)
                    }
                }
            }
            entries.closeEntry()
            entry = entries.nextEntry
        }
    }
    return total
}

private fun writeEntry(entries: ZipInputStream, target: File, onBytes: (Long) -> Unit) {
    // A base name cannot leave targetDir; anything that is not a writable
    // file there (such as "." or "..") simply fails to open.
    BufferedOutputStream(target.outputStream()).use { output ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = entries.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            onBytes(count.toLong())
        }
    }
}

/**
 * Places the files every SD 1.5 conversion starts from (the shared text
 * encoders and friends) next to the uploaded model.
 */
internal suspend fun copyConversionBase(context: Context, modelDir: File) = withContext(Dispatchers.IO) {
    copyAssetsRecursively(context, "cvtbase", modelDir)
}

/**
 * Turns the `model.safetensors` (plus optional `lora.N.safetensors` and
 * `lora.N.weight` files) already placed in [modelDir] into the files the SD 1.5
 * CPU backend loads, with the native converter; run [copyConversionBase] first.
 * Returns false when the model is not SD 1.5; [modelDir] is then left for the
 * caller to delete.
 *
 * [loraCount] is how many of the `lora.N` pairs were placed; they are removed
 * once the converter has consumed them. [onOutput] receives each line it prints.
 */
internal suspend fun convertSd15Model(
    context: Context,
    modelDir: File,
    clipSkip: Int,
    loraCount: Int,
    // Receives the converter as soon as it runs, for a caller that may have to kill it.
    onStart: (Process) -> Unit = {},
    onOutput: suspend (String) -> Unit,
): Boolean = withContext(Dispatchers.IO) {
    val nativeDir = context.applicationInfo.nativeLibraryDir
    val executableFile = File(nativeDir, "libstable_diffusion_core.so")
    if (!executableFile.exists()) {
        throw IOException("Executable not found: ${executableFile.absolutePath}")
    }

    File(modelDir, if (clipSkip == 2) "clip_skip_2.mnn" else "clip_skip_1.mnn")
        .copyTo(File(modelDir, "clip_v2.mnn"), overwrite = true)
    val command = listOf(executableFile.absolutePath, "--convert", modelDir.absolutePath) +
        if (clipSkip == 2) listOf("--clip_skip_2") else emptyList()
    val env = mutableMapOf<String, String>()
    env["LD_LIBRARY_PATH"] = listOf(
        nativeDir,
        "/system/lib64",
        "/vendor/lib64",
        "/vendor/lib64/egl",
    ).joinToString(":")
    env["DSP_LIBRARY_PATH"] = nativeDir

    val process = ProcessBuilder(command).apply {
        directory(File(nativeDir))
        redirectErrorStream(true)
        environment().putAll(env)
    }.start()
    onStart(process)
    process.inputStream.bufferedReader().use { reader ->
        while (true) {
            val line = reader.readLine() ?: break
            Log.i("ModelConvert", "Convert: $line")
            onOutput(line)
        }
    }
    val exitCode = process.waitFor()
    Log.i("ModelConvert", "Conversion process exited with code: $exitCode")
    Log.i("ModelConvert", "Conversion process exited with code: $exitCode")

    val finishedFile = File(modelDir, "finished")
    if (!finishedFile.exists()) return@withContext false

    // Inputs the converted model no longer needs.
    File(modelDir, "model.safetensors").delete()
    File(modelDir, "clip_skip_1.mnn").delete()
    File(modelDir, "clip_skip_2.mnn").delete()
    for (index in 1..loraCount) {
        File(modelDir, "lora.$index.safetensors").delete()
        File(modelDir, "lora.$index.weight").delete()
    }
    true
}

private fun copyAssetsRecursively(context: Context, assetPath: String, targetDir: File) {
    val assets = context.assets.list(assetPath) ?: emptyArray()
    if (assets.isEmpty()) {
        try {
            val fileName = assetPath.substringAfterLast("/")
            context.assets.open(assetPath).use { input ->
                File(targetDir, fileName).outputStream().use { input.copyTo(it) }
            }
        } catch (e: Exception) {
            Log.w("ModelConvert", "Could not copy asset: $assetPath", e)
        }
        return
    }
    for (asset in assets) {
        val subAssetPath = "$assetPath/$asset"
        val subAssets = context.assets.list(subAssetPath) ?: emptyArray()
        if (subAssets.isEmpty()) {
            try {
                context.assets.open(subAssetPath).use { input ->
                    File(targetDir, asset).outputStream().use { input.copyTo(it) }
                }
            } catch (e: Exception) {
                Log.w("ModelConvert", "Could not copy file: $subAssetPath", e)
            }
        } else {
            val subTargetDir = File(targetDir, asset)
            subTargetDir.mkdirs()
            copyAssetsRecursively(context, subAssetPath, subTargetDir)
        }
    }
}

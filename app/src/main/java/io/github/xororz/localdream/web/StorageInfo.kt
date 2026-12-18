package io.github.xororz.localdream.web

import android.content.Context
import io.github.xororz.localdream.data.ModelStorage
import org.json.JSONObject

/** Where models live and whether they can be moved, as the web pages report it. */
internal object StorageInfo {
    fun json(context: Context): JSONObject {
        val location = ModelStorage.location(context)
        val move = ModelStorage.moveState.value
        return JSONObject().apply {
            put("location", location.name.lowercase())
            put("choice_shown", ModelStorage.isChoiceShown(context))
            put("public_supported", ModelStorage.isPublicStorageSupported())
            put("all_files_access", ModelStorage.hasAllFilesAccess())
            put("access_lost", ModelStorage.isAccessLost(context))
            put("pending_move", ModelStorage.pendingMove(context)?.name?.lowercase() ?: JSONObject.NULL)
            put("root", ModelStorage.root(context).absolutePath)
            put("root_usable_bytes", ModelStorage.root(context).usableSpace)
            put("model_bytes", ModelStorage.sizeAt(context, location))
            put(
                "move",
                when (move) {
                    is ModelStorage.MoveState.Moving -> JSONObject()
                        .put("state", "moving")
                        .put("done_bytes", move.doneBytes)
                        .put("total_bytes", move.totalBytes)

                    is ModelStorage.MoveState.Done -> JSONObject().put("state", "done")

                    is ModelStorage.MoveState.Failed -> JSONObject()
                        .put("state", "failed")
                        .put("message", move.message)

                    else -> JSONObject.NULL
                },
            )
        }
    }
}

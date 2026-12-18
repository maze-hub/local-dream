package io.github.xororz.localdream.web

import io.github.xororz.localdream.remote.WebApiException

/** Names a web client may give a model directory or a file inside the models folder. */
internal object ModelIds {
    const val MAX_LENGTH = 64

    // Letters and digits of any script, plus the punctuation model names are
    // made of. No separators, so a name can never leave its parent folder.
    private val MODEL_ID = Regex("""[\p{L}\p{N}_.()\-]+""")
    private val FILE_NAME = Regex("""[\p{L}\p{N}_.()\- ]+""")

    /**
     * The directory name of a custom model, derived the way the app's import
     * dialogs do (spaces dropped), within what a web request may name.
     */
    fun of(name: String): String {
        val id = name.replace(" ", "").trim()
        when {
            id.isEmpty() -> fail("请填写模型名称")
            id.length > MAX_LENGTH -> fail("模型名称不能超过 $MAX_LENGTH 个字符")
            id.startsWith('.') -> fail("模型名称不能以句点开头")
            !MODEL_ID.matches(id) -> fail("模型名称只能包含文字、数字以及 _ . - ( )")
        }
        return id
    }

    /** A plain file name under a folder the request already named. */
    fun fileName(name: String): String {
        val trimmed = name.trim()
        when {
            trimmed.isEmpty() -> fail("缺少文件名")
            trimmed.length > MAX_FILE_NAME_LENGTH -> fail("文件名过长")
            trimmed.startsWith('.') -> fail("文件名不能以句点开头")
            !FILE_NAME.matches(trimmed) -> fail("文件名只能包含文字、数字以及 _ . - ( ) 和空格")
        }
        return trimmed
    }

    private fun fail(message: String): Nothing = throw WebApiException(400, message)

    private const val MAX_FILE_NAME_LENGTH = 200
}

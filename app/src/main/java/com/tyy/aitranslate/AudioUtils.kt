package com.tyy.aitranslate

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.IOException

object AudioUtils {
    /** OpenAI /audio/transcriptions 单个文件上限 25 MB。 */
    const val MAX_BYTES = 25 * 1024 * 1024

    data class AudioData(
        val bytes: ByteArray,
        val fileName: String,
        val mimeType: String
    )

    /**
     * 读取录音器/文件选择器返回的音频 Uri：
     * 限制 25 MB 以内读入内存，修正文件名与 MIME，供 multipart 上传使用。
     */
    fun read(context: Context, uri: Uri): Result<AudioData> {
        return try {
            val resolver = context.contentResolver
            val displayName = queryDisplayName(context, uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')?.substringBefore('?')
            val mime = resolver.getType(uri).orEmpty().ifBlank { mimeFromName(displayName) }
            val name = normalizeName(displayName, mime)

            val input = resolver.openInputStream(uri)
                ?: return Result.failure(IOException(context.getString(R.string.audio_read_failed)))
            val bytes = input.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_BYTES) {
                        return Result.failure(
                            IOException(context.getString(R.string.audio_too_large))
                        )
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            if (bytes.isEmpty()) {
                return Result.failure(IOException(context.getString(R.string.audio_read_failed)))
            }
            Result.success(AudioData(bytes, name, mime))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun mimeFromName(name: String?): String {
        return when (name?.substringAfterLast('.', "")?.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a", "mp4", "aac" -> "audio/mp4"
            "wav" -> "audio/wav"
            "ogg", "oga", "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            "webm" -> "audio/webm"
            "amr", "3gp" -> "audio/amr"
            "aiff", "aif" -> "audio/aiff"
            else -> "application/octet-stream"
        }
    }

    private fun normalizeName(name: String?, mime: String): String {
        val base = name?.trim().orEmpty().ifBlank { "audio" }
        if (base.contains('.')) return base
        val ext = when {
            mime.startsWith("audio/mpeg") -> ".mp3"
            mime.startsWith("audio/mp4") || mime == "audio/aac" -> ".m4a"
            mime.startsWith("audio/wav") || mime.startsWith("audio/x-wav") -> ".wav"
            mime.startsWith("audio/ogg") -> ".ogg"
            mime.startsWith("audio/flac") -> ".flac"
            mime.startsWith("audio/webm") -> ".webm"
            mime.startsWith("audio/amr") -> ".amr"
            mime.startsWith("audio/aiff") -> ".aiff"
            else -> ".m4a"
        }
        return base + ext
    }
}

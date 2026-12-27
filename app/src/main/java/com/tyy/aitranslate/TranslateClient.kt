package com.tyy.aitranslate

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

object TranslateClient {
    private const val CONNECT_TIMEOUT = 20_000
    private const val READ_TIMEOUT = 120_000

    /** 智能模式（图片）的目标语言描述，替换 {{TARGET}} 用。 */
    private const val SMART_IMAGE_TARGET =
        "the automatically determined target language (English if all text is purely Chinese, " +
            "otherwise Simplified Chinese)"

    fun translate(
        profile: ApiProfile,
        text: String,
        target: String,
        promptTemplate: String = Prompts.DEFAULT_TEXT,
        onDelta: ((String) -> Unit)? = null
    ): Result<String> {
        val targetName = Languages.promptName(target)
        val messages = textMessages(text, target, targetName, promptTemplate, strict = false)
        if (onDelta != null) {
            // 优先流式：边生成边上屏减少长文等待；失败/为空/明显未翻译时
            // 静默回退到下方完整非流式路径，已上屏的片段会被终态结果覆盖
            val streamed = executeStream(profile, messages, onDelta)
            val streamedText = streamed.getOrNull()
            if (!streamedText.isNullOrBlank() &&
                !Languages.looksUntranslated(streamedText, target)
            ) {
                return Result.success(streamedText)
            }
        }
        val first = request(profile, messages)
        val translated = first.getOrNull() ?: return first
        // 兜底：明显没翻译（如目标中文却全是英文）时，用更强的提示重试一次
        if (!Languages.looksUntranslated(translated, target)) return first
        val retried = request(
            profile,
            textMessages(text, target, targetName, promptTemplate, strict = true)
        )
        return retried.getOrNull()?.let { Result.success(it) } ?: first
    }

    private fun textMessages(
        text: String,
        target: String,
        targetName: String,
        promptTemplate: String,
        strict: Boolean
    ): JSONArray {
        // 单词和文本的期望输出不同，直接在 user message 里点明，比让模型自己判断更可靠
        val separator = if (Languages.isCjkTarget(target)) "；" else "; "
        val modeHint = if (isSingleWord(text)) {
            "This input is a single word or short term. " +
                "List ALL major meanings separated by \"$separator\". " +
                "If it is a misspelled or non-existent word (e.g., \"theer\"), do NOT guess meanings: " +
                "output one line starting with [INVALID_WORD], followed by a short note in $targetName " +
                "naming the invalid word and the most likely intended word(s)."
        } else {
            "This input is a sentence or paragraph. " +
                "Give exactly ONE accurate, context-appropriate translation. " +
                "Do not list alternatives or add notes."
        }
        var system = Prompts.apply(
            promptTemplate.ifBlank { Prompts.DEFAULT_TEXT },
            targetName
        )
        if (system.isBlank()) {
            system = Prompts.apply(Prompts.DEFAULT_TEXT, targetName)
        }
        if (strict) {
            system += "\n\n" +
                "CRITICAL: Your previous answer was not in $targetName. This is forbidden. " +
                "Rewrite the entire translation in $targetName. Do not answer in the source language."
        }
        return JSONArray().apply {
            put(message("system", system))
            put(
                message(
                    "user",
                    "Translate the text below into $targetName. $modeHint " +
                        "Output only the translation. Do not repeat or keep the source text.\n\n" +
                        "<text>\n$text\n</text>"
                )
            )
        }
    }

    /**
     * 是否为单个词/短词：无空白、无句读标点，且长度很短。
     * 中文等多字节语言收得更紧（2 个码点），避免把「人工智能」这类术语
     * 误判成多义词而输出一堆释义；拉丁等按 20 个码点。
     */
    private fun isSingleWord(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it.isWhitespace() }) return false
        if (trimmed.any { it in "。！？.!?，,;；:：、…" }) return false
        val codePoints = trimmed.codePointCount(0, trimmed.length)
        var han = 0
        var index = 0
        while (index < trimmed.length) {
            val codePoint = Character.codePointAt(trimmed, index)
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) han++
            index += Character.charCount(codePoint)
        }
        return if (han > 0) codePoints <= 2 else codePoints <= 20
    }

    fun translateImage(
        profile: ApiProfile,
        imageBase64: String,
        target: String,
        smart: Boolean,
        promptTemplate: String = Prompts.DEFAULT_IMAGE
    ): Result<String> {
        val targetDesc = if (smart) SMART_IMAGE_TARGET else Languages.promptName(target)
        var system = Prompts.apply(
            promptTemplate.ifBlank { Prompts.DEFAULT_IMAGE },
            targetDesc
        )
        if (system.isBlank()) {
            system = Prompts.apply(Prompts.DEFAULT_IMAGE, targetDesc)
        }
        val content = JSONArray().apply {
            put(
                JSONObject()
                    .put("type", "text")
                    .put("text", "Read all text in this image and translate it.")
            )
            put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$imageBase64")
                    )
            )
        }
        val messages = JSONArray().apply {
            put(message("system", system))
            put(JSONObject().put("role", "user").put("content", content))
        }
        return request(profile, messages)
    }

    private fun message(role: String, content: String): JSONObject {
        return JSONObject().put("role", role).put("content", content)
    }

    private fun request(profile: ApiProfile, messages: JSONArray): Result<String> {
        val first = execute(profile, messages, extras = true)
        val error = first.exceptionOrNull()
        // 部分 OpenAI 兼容服务不认 reasoning_effort / chat_template_kwargs，
        // 会直接返回 400；去掉扩展字段后重试一次，提高兼容性。
        if (error is IOException && error.message?.startsWith("HTTP 400") == true) {
            return execute(profile, messages, extras = false)
        }
        return first
    }

    private fun execute(
        profile: ApiProfile,
        messages: JSONArray,
        extras: Boolean
    ): Result<String> {
        return try {
            if (profile.baseUrl.isBlank()) {
                return Result.failure(IOException("请先在设置中填写接口地址"))
            }
            if (profile.model.isBlank()) {
                return Result.failure(IOException("请先在设置中填写模型名称"))
            }

            val endpoint = endpoint(profile.baseUrl)
            val payload = JSONObject().apply {
                put("model", profile.model.trim())
                put("stream", false)
                put("temperature", 0.1)
                if (extras) {
                    // 关闭思考模式的三类平台写法，全部带上；不认识多余字段的平台
                    // 会报 400，request() 会去掉全部扩展字段重试一次兜底。
                    // thinking.type：GLM/智谱系（文档默认 enabled，必须显式 disabled）
                    put("thinking", JSONObject().put("type", "disabled"))
                    // reasoning_effort：OpenAI 系，none = 关闭思考
                    put("reasoning_effort", "none")
                    // chat_template_kwargs.enable_thinking：vLLM / Qwen 系
                    put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                }
                put("messages", messages)
            }

            val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", userAgent())
                if (profile.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${profile.apiKey.trim()}")
                }
            }

            connection.outputStream.use {
                it.write(payload.toString().toByteArray(Charsets.UTF_8))
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            connection.disconnect()

            if (code !in 200..299) {
                val detail = errorDetail(body)
                return Result.failure(
                    IOException("HTTP $code" + if (detail.isBlank()) "" else "：$detail")
                )
            }

            val json = JSONObject(body)
            val choice = json.optJSONArray("choices")?.optJSONObject(0)
            val content = choice?.optJSONObject("message")?.optString("content")
                ?.takeIf { it.isNotBlank() }
                ?: choice?.optString("text")?.takeIf { it.isNotBlank() }

            if (content.isNullOrBlank()) {
                Result.failure(IOException("接口返回为空，请确认模型名称支持 Chat Completions"))
            } else {
                val cleaned = clean(content)
                if (cleaned.isBlank()) {
                    Result.failure(IOException("模型返回内容为空，请重试或检查自定义提示词"))
                } else {
                    Result.success(cleaned)
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 错误响应体里的可读信息：error.message 优先，否则截前 300 字。 */
    private fun errorDetail(body: String): String {
        return try {
            JSONObject(body).optJSONObject("error")?.optString("message")
        } catch (_: Exception) {
            null
        }.orEmpty().ifBlank { body.take(300) }
    }

    /**
     * 流式请求：SSE 逐行读增量片段并回调 onDelta（在调用线程上执行），
     * 返回 clean 后的完整文本。任何失败/空结果返回 failure，
     * 由调用方静默回退到非流式路径。
     */
    private fun executeStream(
        profile: ApiProfile,
        messages: JSONArray,
        onDelta: (String) -> Unit
    ): Result<String> {
        return try {
            if (profile.baseUrl.isBlank()) {
                return Result.failure(IOException("请先在设置中填写接口地址"))
            }
            if (profile.model.isBlank()) {
                return Result.failure(IOException("请先在设置中填写模型名称"))
            }

            val payload = JSONObject().apply {
                put("model", profile.model.trim())
                put("stream", true)
                put("temperature", 0.1)
                // 关思考三系字段照发（同 execute 的 extras 分支）；
                // 不认这些字段的平台报 400 时流式失败，自动回退非流式链
                put("thinking", JSONObject().put("type", "disabled"))
                put("reasoning_effort", "none")
                put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                put("messages", messages)
            }

            val connection = (URL(endpoint(profile.baseUrl)).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("User-Agent", userAgent())
                if (profile.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${profile.apiKey.trim()}")
                }
            }

            connection.outputStream.use {
                it.write(payload.toString().toByteArray(Charsets.UTF_8))
            }

            val code = connection.responseCode
            if (code !in 200..299) {
                val body = connection.errorStream?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }.orEmpty()
                connection.disconnect()
                val detail = errorDetail(body)
                throw IOException("HTTP $code" + if (detail.isBlank()) "" else "：$detail")
            }

            // SSE：每行 "data: {...}"，[DONE] 结束。只取 choices[0].delta.content；
            // 思考类增量（reasoning_content 等独立字段）天然跳过不会上屏。
            val full = StringBuilder()
            connection.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val delta = try {
                        JSONObject(data).optJSONArray("choices")?.optJSONObject(0)
                            ?.optJSONObject("delta")?.optString("content")
                    } catch (_: Exception) {
                        null
                    }.orEmpty()
                    if (delta.isNotEmpty()) {
                        full.append(delta)
                        onDelta(delta)
                    }
                }
            }
            connection.disconnect()

            val cleaned = clean(full.toString())
            if (cleaned.isBlank()) {
                Result.failure(IOException("模型返回内容为空，请重试或检查自定义提示词"))
            } else {
                Result.success(cleaned)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 拉取平台的模型列表（OpenAI 兼容 GET /models）。
     * 返回排序去重后的模型 id 列表；失败时带 HTTP 状态和接口错误信息。
     */
    fun listModels(baseUrl: String, apiKey: String): Result<List<String>> {
        return try {
            if (baseUrl.isBlank()) {
                return Result.failure(IOException("请先填写接口地址"))
            }
            val connection = (URL(modelsEndpoint(baseUrl)).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = 30_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", userAgent())
                if (apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            connection.disconnect()
            if (code !in 200..299) {
                val message = try {
                    JSONObject(body).optJSONObject("error")?.optString("message")
                } catch (_: Exception) {
                    null
                }
                val detail = if (message.isNullOrBlank()) body.take(300) else message
                return Result.failure(
                    IOException("HTTP $code" + if (detail.isBlank()) "" else "：$detail")
                )
            }
            val data = try {
                JSONObject(body).optJSONArray("data")
            } catch (_: Exception) {
                null
            }
            val models = data?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
                }
            }.orEmpty()
            Result.success(models.distinct().sorted())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 模型列表地址：与 endpoint() 的拼接规则对称（补协议/去尾斜杠/按 path 判断加 /v1）。 */
    private fun modelsEndpoint(baseUrl: String): String {
        var value = baseUrl.trim()
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "https://$value"
        }
        value = value.trimEnd('/')
        if (value.endsWith("/chat/completions")) {
            return value.removeSuffix("/chat/completions") + "/models"
        }
        val path = try {
            URI(value).path.orEmpty()
        } catch (_: Exception) {
            ""
        }
        return if (path.isBlank() || path == "/") {
            "$value/v1/models"
        } else {
            "$value/models"
        }
    }

    private fun userAgent(): String = "AITranslate/${BuildConfig.VERSION_NAME} (Android)"

    /**
     * 语音转写：把音频以 multipart/form-data 上传到 OpenAI 兼容的
     * /audio/transcriptions，返回识别出的文字。模型优先用语音转写模型，
     * 未单独填写时回退到普通模型。
     */
    fun transcribe(
        profile: ApiProfile,
        audio: ByteArray,
        fileName: String,
        mimeType: String
    ): Result<String> {
        return try {
            if (profile.baseUrl.isBlank()) {
                return Result.failure(IOException("请先在设置中填写接口地址"))
            }
            val model = profile.audioModel.trim().ifBlank { profile.model.trim() }
            if (model.isBlank()) {
                return Result.failure(IOException("请先在设置中填写语音模型名称"))
            }
            val safeName = fileName.replace("\"", "").replace("\r", "").replace("\n", "")
                .ifBlank { "audio.m4a" }
            val safeType = mimeType.replace("\r", "").replace("\n", "")
                .ifBlank { "application/octet-stream" }

            val boundary = "----AITranslate" + System.nanoTime()
            val out = ByteArrayOutputStream()
            fun writeText(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
            writeText("--$boundary\r\n")
            writeText("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
            writeText("$model\r\n")
            writeText("--$boundary\r\n")
            writeText("Content-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\n")
            writeText("Content-Type: $safeType\r\n\r\n")
            out.write(audio)
            writeText("\r\n--$boundary--\r\n")
            val payload = out.toByteArray()

            val connection =
                (URL(transcriptionsEndpoint(profile.baseUrl)).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT
                    readTimeout = READ_TIMEOUT
                    doOutput = true
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", userAgent())
                    if (profile.apiKey.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer ${profile.apiKey.trim()}")
                    }
                }
            connection.outputStream.use { it.write(payload) }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }.orEmpty()
            connection.disconnect()

            if (code !in 200..299) {
                val detail = errorDetail(body)
                return Result.failure(
                    IOException("HTTP $code" + if (detail.isBlank()) "" else "：$detail")
                )
            }

            val text = parseTranscript(body)
            if (text.isBlank()) {
                Result.failure(
                    IOException("未识别到语音内容（请确认模型支持 /audio/transcriptions）")
                )
            } else {
                Result.success(text.trim())
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 解析转写响应：标准为 {"text": "..."}，兼容直接返回纯文本的服务。 */
    private fun parseTranscript(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val json = JSONObject(trimmed)
            json.optString("text").ifBlank { json.optString("result") }
        } catch (_: Exception) {
            // 有些兼容服务（response_format=text 类）直接返回纯文本
            if (trimmed.startsWith("<")) "" else trimmed
        }
    }

    /** 语音转写地址：/audio/transcriptions，路径补全规则与 endpoint() 对称。 */
    fun transcriptionsEndpoint(baseUrl: String): String {
        var value = baseUrl.trim()
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "https://$value"
        }
        value = value.trimEnd('/')
        if (value.endsWith("/audio/transcriptions")) return value
        if (value.endsWith("/chat/completions")) {
            return value.removeSuffix("/chat/completions") + "/audio/transcriptions"
        }
        val path = try {
            URI(value).path.orEmpty()
        } catch (_: Exception) {
            ""
        }
        return if (path.isBlank() || path == "/") {
            "$value/v1/audio/transcriptions"
        } else {
            "$value/audio/transcriptions"
        }
    }

    fun endpoint(baseUrl: String): String {
        var value = baseUrl.trim()
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "https://$value"
        }
        value = value.trimEnd('/')
        if (value.endsWith("/chat/completions")) return value
        val path = try {
            URI(value).path.orEmpty()
        } catch (_: Exception) {
            ""
        }
        return if (path.isBlank() || path == "/") {
            "$value/v1/chat/completions"
        } else {
            "$value/chat/completions"
        }
    }

    private fun clean(raw: String): String {
        var text = raw.trim()

        // 过滤模型思考内容：部分模型无视 enable_thinking=false，仍会输出
        // 「思考过程 + </think> + 译文」，甚至把思考重复多遍。
        val closeTags = listOf("</think>", "</thinking>", "</reasoning>", "</thought>")
        var cut = -1
        for (tag in closeTags) {
            val index = text.lastIndexOf(tag)
            if (index >= 0) cut = maxOf(cut, index + tag.length)
        }
        if (cut >= 0) {
            // 取最后一个思考结束标签之后的内容（通常是真正的答案）
            text = text.substring(cut).trim()
        } else {
            // 没有结束标签时，移除成对的思考块
            text = text.replace(
                Regex(
                    "(?is)<(?:think|thinking|reasoning|thought)>" +
                        ".*?</(?:think|thinking|reasoning|thought)>"
                ),
                " "
            ).trim()
        }

        // 去掉 Markdown 代码围栏
        if (text.startsWith("```") && text.endsWith("```")) {
            text = text.removePrefix("```").removeSuffix("```").trim()
            val firstLine = text.lineSequence().firstOrNull().orEmpty()
            // 围栏语言标记只可能是 ASCII 字母数字（json/text/bash…）。
            // 之前只看「短且无空格」，"你好"、{"a":1} 这类译文首行会被误当成
            // 语言标记剥掉，导致译文首行丢失甚至整条译文变空。
            val looksLikeLangTag = firstLine.length in 1..12 &&
                firstLine.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "+-#" }
            if (looksLikeLangTag) {
                text = text.substringAfter('\n', "").trim()
            }
        }
        // 过滤后为空时返回空串，由调用方按失败处理，避免把思考内容当成译文
        return text
    }
}

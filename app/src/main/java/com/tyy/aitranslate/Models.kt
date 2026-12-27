package com.tyy.aitranslate

data class ApiProfile(
    val id: Long,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    /** 语音转写模型（/audio/transcriptions），留空时回退使用 model。 */
    val audioModel: String = ""
)

data class HistoryEntry(
    val id: Long,
    val source: String,
    val target: String,
    val input: String,
    val output: String,
    val time: Long,
    val image: Boolean = false
)

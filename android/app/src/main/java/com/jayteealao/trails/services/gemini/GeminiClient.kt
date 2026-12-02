package com.jayteealao.trails.services.gemini

import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.jayteealao.trails.di.DEFAULT_GEMINI_MODEL_NAME
import com.jayteealao.trails.di.GEMINI_MODEL_NAME_KEY
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** The whole reply the model is told to give when it cannot read the article. */
internal const val UNREADABLE_REPLY = "UNREADABLE"

/**
 * The summary in a model reply, or null when the reply is not one: blank, the
 * [UNREADABLE_REPLY] marker, or wholly a JSON object or array (the model's way of reporting an error,
 * such as `{"error": "Unable to access the specified URL..."}`). A summary that only starts
 * with a bracket, such as `[Name] sent us a tip...`, is kept. A null reply is never stored.
 */
internal fun summaryFromReply(raw: String): String? {
    val text = raw.trim()
    if (text.isEmpty() || text.trimEnd('.').equals(UNREADABLE_REPLY, ignoreCase = true)) return null
    val unfenced = text.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    val isJson = (unfenced.startsWith("{") && unfenced.endsWith("}")) || (unfenced.startsWith("[") && unfenced.endsWith("]"))
    return if (isJson) null else text
}

@Singleton
class GeminiClient @Inject constructor(
    private val remoteConfig: FirebaseRemoteConfig,
) {

    private val modelMutex = Mutex()
    private val cachedModels = mutableMapOf<ModelKey, GenerativeModel>()
    private val systemInstruction: Content by lazy { buildSystemInstruction() }

    /**
     * Fetches a summary for an article by reading its URL content.
     * This method uses URL context tool to read the article, then generates an editorial summary.
     * The summary is saved as the article's excerpt when the article has none.
     */
    suspend fun fetchArticleSummary(request: ArticleSummaryRequest): ArticleSummaryResult {
        return runCatching {
            val model = getGenerativeModel(useUrlContext = true)
            val prompt = buildArticleSummaryPrompt(request)
            val response = model.generateContent(
                content {
                    text(prompt)
                }
            )
            val raw = response.text ?: throw GeminiClientException("Gemini returned an empty response")
            val summary = summaryFromReply(raw)
                ?: throw GeminiClientException("Gemini returned no usable summary")
            ArticleSummaryResult.Success(summary)
        }.getOrElse { throwable ->
            ArticleSummaryResult.Error(
                message = throwable.message ?: "Failed to fetch article summary",
                cause = throwable
            )
        }
    }

    private fun buildSystemInstruction(): Content = content(role = "system") {
        text(
            """
            You are an editorial assistant helping organise saved reading lists.
            Reply with plain text only: no JSON, no markdown, no explanations.
            If you cannot read the article at the URL, reply with exactly $UNREADABLE_REPLY and nothing else.
            """.trimIndent()
        )
    }

    /**
     * The Gemini model to call: the Remote Config `model_name` value, trimmed, or the in-app
     * default when the value is blank. Read at each request, so a newly activated value takes
     * effect on the next call without a restart.
     */
    internal fun modelName(): String =
        remoteConfig.getString(GEMINI_MODEL_NAME_KEY).trim().ifBlank { DEFAULT_GEMINI_MODEL_NAME }

    @OptIn(PublicPreviewAPI::class)
    private suspend fun getGenerativeModel(
        useUrlContext: Boolean,
    ): GenerativeModel = modelMutex.withLock {
        val name = modelName()
        val key = ModelKey(name, useUrlContext)
        cachedModels[key]?.let { return it }

        val tools = if (useUrlContext) listOf(Tool.urlContext()) else emptyList()

        Timber.d("Gemini model %s", name)

        try {
            val model = Firebase.ai(
                backend = GenerativeBackend.googleAI()
            ).generativeModel(
                modelName = name,
                generationConfig = generationConfig {
                    // responseMimeType cannot be used with tools, so only set it when tools are empty
                    if (!useUrlContext) {
                        responseMimeType = "application/json"
                    }
                },
                tools = tools,
                systemInstruction = systemInstruction,
            )
            cachedModels[key] = model
            return model
        } catch (e: Exception) {
            Timber.e(e, "getGenerativeModel: Failed to create model")
            throw e
        }
    }

    private fun buildArticleSummaryPrompt(request: ArticleSummaryRequest): String {
        return buildString {
            appendLine("Use urlcontext to read the article at the provided URL.")
            appendLine()
            appendLine("Article title: ${request.title.trim()}")
            appendLine("Article URL: ${request.url}")
            appendLine()
            appendLine("Generate a concise editorial summary (2-3 sentences) of the article's main content.")
            appendLine("The summary should:")
            appendLine("- Be informative and capture the key points")
            appendLine("- Never begin with definitive articles (The, This, These, Those, That)")
            appendLine("- Be suitable for a reading list description")
            appendLine("- Return ONLY the summary text, no JSON, no markdown, no extra formatting")
        }
    }

    data class ArticleSummaryRequest(
        val articleId: String,
        val title: String,
        val url: String,
    )

    sealed class ArticleSummaryResult {
        data class Success(val summary: String) : ArticleSummaryResult()
        data class Error(val message: String, val cause: Throwable? = null) : ArticleSummaryResult()
    }

    class GeminiClientException(message: String, cause: Throwable? = null) : Exception(message, cause)

    private data class ModelKey(
        val modelName: String,
        val useUrlContext: Boolean,
    )
}

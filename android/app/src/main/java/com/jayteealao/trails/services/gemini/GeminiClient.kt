package com.jayteealao.trails.services.gemini

import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.jayteealao.trails.di.DEFAULT_GEMINI_MODEL_NAME
import com.jayteealao.trails.di.GEMINI_MODEL_NAME_KEY
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GeminiClient @Inject constructor(
    private val remoteConfig: FirebaseRemoteConfig,
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val modelMutex = Mutex()
    private val cachedModels = mutableMapOf<ModelKey, GenerativeModel>()
    private val systemInstruction: Content by lazy { buildSystemInstruction() }

    // Define response schema for tag suggestions
    private val tagSuggestionSchema = Schema.obj(
        mapOf("tags" to Schema.array(Schema.string()))
    )

    /**
     * Fetches tag suggestions for an article using structured JSON output.
     * This method does NOT use URL context - it relies on the provided title and description.
     * If an article has no description, call fetchArticleSummary first to generate one.
     */
    @Deprecated("Tag suggestions now come from the backend; this goes with the tag sheet's Refresh control.")
    suspend fun fetchTagSuggestions(request: TagSuggestionRequest): TagSuggestionResult {
//        Timber.d("fetchTagSuggestions: Starting for article ${request.articleId}")
//        Timber.d("fetchTagSuggestions: Title=${request.title}")
//        Timber.d("fetchTagSuggestions: Description=${request.description?.take(100)}")
//        Timber.d("fetchTagSuggestions: Available tags count=${request.availableTags.size}")

        return runCatching {
//            Timber.d("fetchTagSuggestions: Getting generative model (no URL context, structured JSON)...")
            val model = getStructuredTagSuggestionModel()
//            Timber.d("fetchTagSuggestions: Model obtained successfully")

            val prompt = buildTagSuggestionPrompt(request)
//            Timber.d("fetchTagSuggestions: Prompt built (${prompt.length} chars)")
//            Timber.d("fetchTagSuggestions: Calling generateContent...")

            val response = model.generateContent(
                content {
                    text(prompt)
                }
            )

//            Timber.d("fetchTagSuggestions: Response received")
            val raw = response.text ?: throw GeminiClientException("Gemini returned an empty response")
//            Timber.d("fetchTagSuggestions: Response text length=${raw.length}")
//            Timber.d("fetchTagSuggestions: Response text=$raw")

            // With structured JSON, we get pure JSON (no markdown fences)
            val payload = json.decodeFromString<TagSuggestionResponse>(raw)
//            Timber.d("fetchTagSuggestions: JSON parsed, tags=${payload.tags}")

            val tags = filterAndNormalizeTags(payload.tags.orEmpty(), request.availableTags)
//            Timber.d("fetchTagSuggestions: Filtered tags count=${tags.size}, tags=$tags")

            TagSuggestionResult.Success(tags)
        }.getOrElse { throwable ->
            Timber.e(throwable, "Failed to fetch Gemini tag suggestions")
//            Timber.e("fetchTagSuggestions: Error type=${throwable::class.simpleName}")
//            Timber.e("fetchTagSuggestions: Error message=${throwable.message}")
            TagSuggestionResult.Error(
                message = throwable.message ?: "Failed to fetch tag suggestions",
                cause = throwable
            )
        }
    }

    /**
     * Fetches a summary for an article by reading its URL content.
     * This method uses URL context tool to read the article, then generates an editorial summary.
     * The summary is saved as the article's excerpt when the article has none.
     */
    suspend fun fetchArticleSummary(request: ArticleSummaryRequest): ArticleSummaryResult {
//        Timber.d("fetchArticleSummary: Starting for article ${request.articleId}")
//        Timber.d("fetchArticleSummary: Title=${request.title}")
//        Timber.d("fetchArticleSummary: URL=${request.url}")

        return runCatching {
//            Timber.d("fetchArticleSummary: Getting generative model (with URL context)...")
            val model = getGenerativeModel(useUrlContext = true)
//            Timber.d("fetchArticleSummary: Model obtained successfully")

            val prompt = buildArticleSummaryPrompt(request)
//            Timber.d("fetchArticleSummary: Prompt built (${prompt.length} chars)")
//            Timber.d("fetchArticleSummary: Calling generateContent...")

            val response = model.generateContent(
                content {
                    text(prompt)
                }
            )

//            Timber.d("fetchArticleSummary: Response received")
            val raw = response.text ?: throw GeminiClientException("Gemini returned an empty response")
//            Timber.d("fetchArticleSummary: Response text length=${raw.length}")

            // Clean response - system instructions should guide to return plain text summary
            val summary = raw.trim()
//            Timber.d("fetchArticleSummary: Summary generated (${summary.length} chars)")

            ArticleSummaryResult.Success(summary)
        }.getOrElse { throwable ->
//            Timber.e(throwable, "Failed to fetch article summary")
//            Timber.e("fetchArticleSummary: Error type=${throwable::class.simpleName}")
//            Timber.e("fetchArticleSummary: Error message=${throwable.message}")
            ArticleSummaryResult.Error(
                message = throwable.message ?: "Failed to fetch article summary",
                cause = throwable
            )
        }
    }

    private fun buildSystemInstruction(): Content = content(role = "system") {
//        Timber.d("buildSystemInstruction: Building system instruction")
        text(
            """
            You are an editorial assistant helping organise saved reading lists. All responses must strictly be valid JSON.
            Never emit explanations or markdown outside of the JSON object.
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
        val key = ModelKey(name, useUrlContext, useSchema = false)
        cachedModels[key]?.let {
//            Timber.d("getGenerativeModel: Returning cached model")
            return it
        }

//        Timber.d("getGenerativeModel: Creating new model instance")
        val tools = if (useUrlContext) {
//            Timber.d("getGenerativeModel: Adding URL context tool")
            listOf(Tool.urlContext())
        } else {
//            Timber.d("getGenerativeModel: No tools")
            emptyList()
        }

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

//            Timber.d("getGenerativeModel: Model created successfully")
            cachedModels[key] = model
            return model
        } catch (e: Exception) {
            Timber.e(e, "getGenerativeModel: Failed to create model")
            throw e
        }
    }

    /**
     * Gets a GenerativeModel specifically configured for tag suggestions with structured JSON schema.
     * This model doesn't use URL context, allowing us to use responseSchema for guaranteed JSON structure.
     */
    @OptIn(PublicPreviewAPI::class)
    private suspend fun getStructuredTagSuggestionModel(): GenerativeModel = modelMutex.withLock {
        val name = modelName()
        val key = ModelKey(name, useUrlContext = false, useSchema = true)
        cachedModels[key]?.let {
//            Timber.d("getStructuredTagSuggestionModel: Returning cached model")
            return it
        }

        Timber.d("Gemini model %s", name)

        try {
            val model = Firebase.ai(
                backend = GenerativeBackend.googleAI()
            ).generativeModel(
                modelName = name,
                generationConfig = generationConfig {
                    maxOutputTokens = 30000  // Reduced - we only need a simple JSON array
                    responseMimeType = "application/json"
                    responseSchema = tagSuggestionSchema
                },
                // No tools when using responseSchema
                tools = emptyList(),
                systemInstruction = systemInstruction,
            )

//            Timber.d("getStructuredTagSuggestionModel: Model created successfully with schema")
            cachedModels[key] = model
            return model
        } catch (e: Exception) {
            Timber.e(e, "getStructuredTagSuggestionModel: Failed to create model")
            throw e
        }
    }

    private fun buildTagSuggestionPrompt(request: TagSuggestionRequest): String {
        // Limit tag list to prevent token overflow
//        val limitedTags = if (request.availableTags.size > MAX_TAGS_IN_PROMPT) {
//            Timber.d("buildTagSuggestionPrompt: Limiting tags from ${request.availableTags.size} to $MAX_TAGS_IN_PROMPT")
//            request.availableTags.take(MAX_TAGS_IN_PROMPT)
//        } else {
//            request.availableTags
//        }

        val allowedTags = if (request.availableTags.isEmpty()) {
            "none"
        } else {
            request.availableTags.joinToString(", ")
        }

        return buildString {
            appendLine("Title: ${request.title.trim()}")
            request.description?.takeIf { it.isNotBlank() }?.let {
                // Limit description to 500 chars to reduce token usage
                appendLine("Description: $it")
            }
            appendLine()
            appendLine("Available tags: $allowedTags")
            appendLine()
            appendLine("Select up to ${MAX_TAG_SUGGESTIONS} most relevant tags.")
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

    private fun filterAndNormalizeTags(tags: List<String>, allowedTags: List<String>): List<String> {
        val normalizedAllowed = allowedTags.associateBy { it.trim().lowercase(Locale.US) }
        return tags
            .mapNotNull { candidate ->
                val key = candidate.trim().lowercase(Locale.US)
                normalizedAllowed[key]
            }
            .distinct()
            .take(MAX_TAG_SUGGESTIONS)
    }

    @Deprecated("Tag suggestions now come from the backend; this goes with the tag sheet's Refresh control.")
    data class TagSuggestionRequest(
        val articleId: String,
        val title: String,
        val description: String?,
        val url: String?,
        val availableTags: List<String>,
    )

    data class ArticleSummaryRequest(
        val articleId: String,
        val title: String,
        val url: String,
    )

    @Deprecated("Tag suggestions now come from the backend; this goes with the tag sheet's Refresh control.")
    sealed class TagSuggestionResult {
        data class Success(val tags: List<String>) : TagSuggestionResult()
        data class Error(val message: String, val cause: Throwable? = null) : TagSuggestionResult()
    }

    sealed class ArticleSummaryResult {
        data class Success(val summary: String) : ArticleSummaryResult()
        data class Error(val message: String, val cause: Throwable? = null) : ArticleSummaryResult()
    }

    class GeminiClientException(message: String, cause: Throwable? = null) : Exception(message, cause)

    @Serializable
    private data class TagSuggestionResponse(
        val tags: List<String>? = emptyList(),
    )

    private data class ModelKey(
        val modelName: String,
        val useUrlContext: Boolean,
        val useSchema: Boolean = false,
    )

    companion object {
        private const val MAX_TAG_SUGGESTIONS = 8
//        private const val MAX_TAGS_IN_PROMPT = 100  // Limit tags to prevent token overflow
    }
}

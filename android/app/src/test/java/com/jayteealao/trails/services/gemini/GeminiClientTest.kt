package com.jayteealao.trails.services.gemini

import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.jayteealao.trails.di.DEFAULT_GEMINI_MODEL_NAME
import com.jayteealao.trails.di.GEMINI_MODEL_NAME_KEY
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GeminiClientTest {

    private lateinit var remoteConfig: FirebaseRemoteConfig
    private lateinit var geminiClient: GeminiClient

    @Before
    fun setUp() {
        remoteConfig = mockk()
        every { remoteConfig.getString(any()) } returns ""
        geminiClient = GeminiClient(remoteConfig)
    }

    @Test
    fun `modelName uses the in-app default when Remote Config has no value`() {
        every { remoteConfig.getString("model_name") } returns ""

        assertEquals("gemini-3.5-flash-lite", geminiClient.modelName())
    }

    @Test
    fun `modelName uses the in-app default when the Remote Config value is blank`() {
        every { remoteConfig.getString("model_name") } returns "  "

        assertEquals("gemini-3.5-flash-lite", geminiClient.modelName())
    }

    @Test
    fun `modelName uses the Remote Config value when one is set`() {
        every { remoteConfig.getString("model_name") } returns "gemini-3.6-flash"

        assertEquals("gemini-3.6-flash", geminiClient.modelName())
    }

    @Test
    fun `modelName trims the Remote Config value`() {
        every { remoteConfig.getString("model_name") } returns " gemini-3.6-flash "

        assertEquals("gemini-3.6-flash", geminiClient.modelName())
    }

    @Test
    fun `the Remote Config key and the in-app default match the published parameter`() {
        assertEquals("model_name", GEMINI_MODEL_NAME_KEY)
        assertEquals("gemini-3.5-flash-lite", DEFAULT_GEMINI_MODEL_NAME)
    }

    @Test
    fun `buildArticleSummaryPrompt includes URL and title`() = runTest {
        // Given
        val request = GeminiClient.ArticleSummaryRequest(
            articleId = "123",
            title = "Test Article",
            url = "https://example.com/article"
        )

        // When
        val prompt = geminiClient.javaClass
            .getDeclaredMethod("buildArticleSummaryPrompt", GeminiClient.ArticleSummaryRequest::class.java)
            .apply { isAccessible = true }
            .invoke(geminiClient, request) as String

        // Then
        assertTrue(prompt.contains("Use urlcontext to read the article"))
        assertTrue(prompt.contains("Article title: Test Article"))
        assertTrue(prompt.contains("Article URL: https://example.com/article"))
        assertTrue(prompt.contains("Generate a concise editorial summary"))
        assertTrue(prompt.contains("Return ONLY the summary text"))
    }

    @Test
    fun `ArticleSummaryResult Success contains summary`() {
        // Given
        val summary = "This is a test summary of the article content."

        // When
        val result = GeminiClient.ArticleSummaryResult.Success(summary)

        // Then
        assertEquals(summary, result.summary)
    }

    @Test
    fun `ArticleSummaryResult Error contains message`() {
        // Given
        val message = "Failed to fetch summary"

        // When
        val result = GeminiClient.ArticleSummaryResult.Error(message)

        // Then
        assertEquals(message, result.message)
    }

    @Test
    fun `summaryFromReply keeps a plain summary, trimmed`() {
        assertEquals("Rivers carve valleys over millennia.", summaryFromReply("  Rivers carve valleys over millennia.\n"))
        assertEquals("[David] sent us a tip about a company.", summaryFromReply("[David] sent us a tip about a company."))
        assertEquals("{Alice, Bob}@example.edu wrote a paper.", summaryFromReply("{Alice, Bob}@example.edu wrote a paper."))
    }

    @Test
    fun `summaryFromReply refuses an error object, a fenced JSON reply, the unreadable marker and a blank reply`() {
        assertNull(summaryFromReply("{\"error\": \"Unable to access the specified URL to generate a summary.\"}"))
        assertNull(summaryFromReply("```json\n{\"summary\": \"x\"}\n```"))
        assertNull(summaryFromReply("[\"x\"]"))
        assertNull(summaryFromReply("UNREADABLE"))
        assertNull(summaryFromReply("unreadable."))
        assertNull(summaryFromReply("   "))
    }
}
